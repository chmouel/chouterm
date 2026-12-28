use herdr_protocol::hc::{
    documents::{APP_DOCUMENT, Document, Documents},
    events::{DocumentKey, Snapshot},
    generated::DocSetParams,
    projection::{self, View},
};
use serde::{Deserialize, Serialize};
use serde_json::Value;

pub fn document_key() -> DocumentKey {
    DocumentKey {
        machine: None,
        name: APP_DOCUMENT.into(),
    }
}

#[derive(Default, Deserialize, Serialize, Clone, PartialEq, Debug)]
pub struct Focus {
    pub space: String,
    pub tab: String,
    pub pane: String,
    pub terminal: String,
    pub created: u64,
}

impl Focus {
    pub fn desktop(bytes: &[u8]) -> Option<Self> {
        let v: Value = serde_json::from_slice(bytes).ok()?;
        let space = v["active"].as_str()?;
        let tab = v["spaces"][space].as_str().unwrap_or_default();
        let pane = v["tabs"][tab]["focused"].as_str().unwrap_or_default();
        Some(Self {
            space: space.into(),
            tab: tab.into(),
            pane: pane.into(),
            terminal: String::new(),
            created: 0,
        })
    }
}

#[derive(Serialize, PartialEq, Debug)]
pub struct Pane {
    pub id: String,
    pub title: String,
    pub terminal: String,
    pub created: u64,
}

#[derive(Serialize, PartialEq, Debug)]
pub struct Tab {
    pub id: String,
    pub title: String,
    pub panes: Vec<Pane>,
}

#[derive(Default, Serialize, PartialEq, Debug)]
pub struct Layout {
    pub space: String,
    pub version: u64,
    pub tabs: Vec<Tab>,
    pub shared: bool,
}

fn title(raw: &str) -> String {
    raw.chars().filter(|c| !c.is_control()).take(160).collect()
}

impl Layout {
    pub fn read(
        snapshot: &Snapshot,
        docs: &Documents,
        space: &str,
        initial: bool,
    ) -> Result<Self, herdr_protocol::hc::Error> {
        let projection = projection::project("", snapshot, docs, &View::default())?;
        let model = &projection.snapshot;
        let local = |id: &str| {
            projection
                .spaces
                .get(id)
                .filter(|s| s.key.machine.is_none())
        };
        let mut spaces = model.workspaces.iter().filter_map(|s| {
            let location = local(&s.workspace_id)?;
            (s.pane_count > 0.0).then_some((&s.workspace_id, location))
        });
        let chosen = spaces
            .clone()
            .find(|(_, s)| s.space == space)
            .or_else(|| if initial { spaces.next() } else { None });
        let Some((workspace, location)) = chosen else {
            return Ok(Self {
                space: space.to_owned(),
                ..Default::default()
            });
        };
        let mut layout = Layout {
            space: location.space.clone(),
            version: docs.get(&document_key()).map_or(0, |d| d.version),
            shared: !location.virtual_space,
            tabs: vec![],
        };
        for tab in model.tabs.iter().filter(|t| t.workspace_id == *workspace) {
            let raw = &projection.tabs[&tab.tab_id];
            let mut panes = vec![];
            for pane in model.panes.iter().filter(|p| p.tab_id == tab.tab_id) {
                let node = &projection.panes[&pane.pane_id];
                let Some(t) = snapshot.terminal(&pane.terminal_id) else {
                    continue;
                };
                if t.address.contains('/') {
                    continue;
                }
                let name = pane
                    .label
                    .as_deref()
                    .or(pane.terminal_title.as_deref())
                    .or(pane.title.as_deref())
                    .or_else(|| t.foreground.as_ref().map(|f| f.name.as_str()))
                    .or_else(|| t.argv.first().and_then(|a| a.rsplit('/').next()))
                    .unwrap_or("Shell");
                panes.push(Pane {
                    id: node.node.clone(),
                    title: title(name),
                    terminal: t.address.clone(),
                    created: t.created_ms,
                });
            }
            if let Some(first) = panes.first() {
                let name = if tab.label_is_custom == Some(true) {
                    title(&tab.label)
                } else {
                    first.title.clone()
                };
                layout.shared &= !raw.virtual_tab;
                layout.tabs.push(Tab {
                    id: raw.tab.clone(),
                    title: name,
                    panes,
                });
            }
        }
        Ok(layout)
    }

    pub fn resolve(&self, hint: &Focus, fallback: bool) -> Option<Focus> {
        if self.space != hint.space && !fallback {
            return None;
        }
        let tab = self
            .tabs
            .iter()
            .find(|t| self.space == hint.space && t.id == hint.tab)
            .or_else(|| self.tabs.first().filter(|_| fallback))?;
        let pane = tab
            .panes
            .iter()
            .find(|p| {
                tab.id == hint.tab
                    && self.space == hint.space
                    && p.id == hint.pane
                    && (hint.terminal.is_empty()
                        || (p.terminal == hint.terminal && p.created == hint.created))
            })
            .or_else(|| tab.panes.first().filter(|_| fallback))?;
        Some(Focus {
            space: self.space.clone(),
            tab: tab.id.clone(),
            pane: pane.id.clone(),
            terminal: pane.terminal.clone(),
            created: pane.created,
        })
    }

    pub fn initial(&self, desktop: &Focus, saved: Option<&Focus>) -> Option<Focus> {
        self.resolve(desktop, false)
            .or_else(|| saved.and_then(|hint| self.resolve(hint, false)))
            .or_else(|| self.resolve(desktop, true))
    }

    pub fn neighbor(
        &self,
        snapshot: &Snapshot,
        docs: &Documents,
        focus: &Focus,
        action: &str,
    ) -> Result<Option<(Self, Focus)>, herdr_protocol::hc::Error> {
        let p = projection::project("", snapshot, docs, &View::default())?;
        let mut spaces: Vec<_> = p
            .snapshot
            .workspaces
            .iter()
            .filter(|s| s.pane_count > 0.0)
            .filter_map(|s| p.spaces.get(&s.workspace_id))
            .filter(|s| s.key.machine.is_none())
            .collect();
        let backward = action.starts_with("prev_");
        if backward {
            spaces.reverse();
        }
        let Some(at) = spaces.iter().position(|s| s.space == self.space) else {
            return Ok(None);
        };
        let target = match action {
            "next_workspace" | "prev_workspace" if spaces.len() > 1 => {
                let next = Self::read(
                    snapshot,
                    docs,
                    &spaces[(at + 1) % spaces.len()].space,
                    false,
                )?;
                next.resolve(&Focus::default(), true)
                    .map(|target| (next, target))
            }
            "next_agent" | "prev_agent" => {
                let mut panes: Vec<_> = self
                    .tabs
                    .iter()
                    .flat_map(|tab| tab.panes.iter().map(move |pane| (tab, pane)))
                    .collect();
                if backward {
                    panes.reverse();
                }
                let Some(i) = panes.iter().position(|(_, p)| p.terminal == focus.terminal) else {
                    return Ok(None);
                };
                let len = panes.len();
                let target =
                    panes
                        .into_iter()
                        .cycle()
                        .skip(i + 1)
                        .take(len - 1)
                        .find(|(_, pane)| {
                            p.snapshot
                                .agents
                                .iter()
                                .any(|a| a.terminal_id == pane.terminal)
                        });
                let Some((tab, pane)) = target else {
                    return Ok(None);
                };
                Some((
                    Self::read(snapshot, docs, &self.space, false)?,
                    Focus {
                        space: self.space.clone(),
                        tab: tab.id.clone(),
                        pane: pane.id.clone(),
                        terminal: pane.terminal.clone(),
                        created: pane.created,
                    },
                ))
            }
            _ => None,
        };
        Ok(target)
    }

    pub fn insert_tab(
        &self,
        doc: &Document,
        after: &str,
        tab: serde_json::Value,
    ) -> Option<DocSetParams> {
        if !self.shared || self.version != doc.version {
            return None;
        }
        let mut value = doc.value.clone();
        let tabs = value["spaces"]
            .as_array_mut()?
            .iter_mut()
            .find(|s| s["id"] == self.space)?["tabs"]
            .as_array_mut()?;
        let index = tabs.iter().position(|t| t["id"] == after)?;
        tabs.insert(index + 1, tab);
        doc.write(&document_key(), value).ok()
    }

    pub fn reorder(
        &self,
        doc: &Document,
        version: u64,
        from: &str,
        to: &str,
    ) -> Option<DocSetParams> {
        if !self.shared || version != doc.version || from == to {
            return None;
        }
        let mut value = doc.value.clone();
        let space = value["spaces"]
            .as_array_mut()?
            .iter_mut()
            .find(|s| s["id"] == self.space)?;
        let tabs = space["tabs"].as_array_mut()?;
        let source = tabs.iter().position(|t| t["id"] == from)?;
        let destination = tabs.iter().position(|t| t["id"] == to)?;
        let moved = tabs.remove(source);
        tabs.insert(destination, moved);
        doc.write(&document_key(), value).ok()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn fixture() -> (Snapshot, Documents, Focus) {
        let terms:Vec<_>=(1..=4).map(|id|json!({
            "address":format!("t{id}"),"argv":["sh"],"cols":80,"rows":24,"created_ms":1,
            "labels":{},"cwd":"/","screen":"normal","state":"live","title":format!("shell{id}")
        })).collect();
        let snapshot =
            Snapshot::new(serde_json::from_value(json!({"seq":1,"terminals":terms})).unwrap())
                .unwrap();
        let mut docs = Documents::default();
        let value = json!({"extra":{"unknown":true},"spaces":[
            {"id":"other","tabs":[{"id":"other","root":{"id":"a","content":{"terminal":"t1"}}}]},
            {"id":"work","tabs":[
                {"id":"edit","name":"editor","extra":42,"root":{"id":"b","content":{"terminal":"t2"}}},
                {"id":"test","name":"tests","root":{"children":[{"id":"c","content":{"terminal":"t3"}},{"id":"d","content":{"terminal":"t4"}}]}}
            ]}
        ]});
        docs.apply(document_key(), Document { value, version: 5 })
            .unwrap();
        let hint = Focus::desktop(
            br#"{"active":"work","spaces":{"work":"test"},"tabs":{"test":{"focused":"d"}}}"#,
        )
        .unwrap();
        (snapshot, docs, hint)
    }

    #[test]
    fn new_tab_preserves_unknown_fields_and_workspace_navigation_is_local() {
        let (snapshot, docs, hint) = fixture();
        let layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        let focus = layout.resolve(&hint, false).unwrap();
        let (_, neighbor) = layout
            .neighbor(&snapshot, &docs, &focus, "prev_workspace")
            .unwrap()
            .unwrap();
        assert_eq!(neighbor.terminal, "t1");
        let doc = docs.get(&document_key()).unwrap();
        let new = layout.insert_tab(doc, "edit", json!({"id":"new"})).unwrap();
        assert_eq!(new.value["spaces"][1]["tabs"][0]["extra"], 42);
        assert_eq!(new.value["spaces"][1]["tabs"][1]["id"], "new");
        assert!(layout.insert_tab(doc, "missing", json!({})).is_none());
    }

    #[test]
    fn desktop_focus_is_scoped_to_workspace_and_reconnect_never_substitutes_a_pane() {
        let (snapshot, docs, hint) = fixture();
        let layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        assert_eq!(layout.tabs.len(), 2);
        assert_eq!(layout.tabs[1].title, "tests");
        assert_eq!(layout.tabs[1].panes[1].title, "shell4");
        let mut saved = layout.resolve(&hint, true).unwrap();
        assert_eq!(saved.terminal, "t4");
        assert_eq!(
            layout.initial(&Focus::default(), Some(&saved)),
            Some(saved.clone())
        );
        saved.created += 1;
        assert!(layout.resolve(&saved, false).is_none());
        saved.terminal = "replaced".into();
        assert!(layout.resolve(&saved, false).is_none());
        let stale = Focus {
            tab: "other".into(),
            ..hint
        };
        assert_eq!(layout.resolve(&stale, true).unwrap().terminal, "t2");
        assert!(
            Layout::read(&snapshot, &docs, "removed", false)
                .unwrap()
                .tabs
                .is_empty()
        );
    }
    #[test]
    fn shared_move_preserves_unknown_fields_and_rejects_stale_revision() {
        let (snapshot, docs, hint) = fixture();
        let layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        let doc = docs.get(&document_key()).unwrap();
        assert!(layout.reorder(doc, 4, "test", "edit").is_none());
        let write = layout.reorder(doc, 5, "test", "edit").unwrap();
        assert_eq!(write.version, 5);
        assert_eq!(write.value["extra"]["unknown"], true);
        assert_eq!(write.value["spaces"][1]["tabs"][1]["extra"], 42);
    }
}
