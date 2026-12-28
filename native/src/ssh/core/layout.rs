use herdr_protocol::hc::{
    documents::{APP_DOCUMENT, Document, Documents},
    events::{DocumentKey, Snapshot},
    generated::DocSetParams,
    projection::{self, View},
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;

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
    pub agent: Option<String>,
    pub status: herdr_protocol::control::HerdrAgentStatus,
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
    pub spaces: Vec<Space>,
}

#[derive(Serialize, PartialEq, Debug)]
pub struct Space {
    pub id: String,
    pub title: String,
    pub tabs: Vec<Tab>,
    pub shared: bool,
}

fn title(raw: &str) -> String {
    raw.chars().filter(|c| !c.is_control()).take(160).collect()
}

fn workspace_title(space: &Value) -> String {
    if let Some(name) = space["name"]
        .as_str()
        .map(title)
        .filter(|name| !name.trim().is_empty())
    {
        return name;
    }
    space["folder"]
        .as_str()
        .and_then(|folder| std::path::Path::new(folder).file_name())
        .and_then(|name| name.to_str())
        .map(title)
        .filter(|name| !name.trim().is_empty())
        .unwrap_or_default()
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
        let mut panes_by_tab = HashMap::new();
        for pane in &model.panes {
            panes_by_tab
                .entry(&pane.tab_id)
                .or_insert_with(Vec::new)
                .push(pane);
        }
        let mut tabs_by_space = HashMap::new();
        for tab in &model.tabs {
            tabs_by_space
                .entry(&tab.workspace_id)
                .or_insert_with(Vec::new)
                .push(tab);
        }
        // The protocol projection omits the folder used for unnamed desktop spaces.
        let mut desktop_spaces = HashMap::new();
        if let Some(raw) = docs
            .get(&document_key())
            .and_then(|doc| doc.value["spaces"].as_array())
        {
            for (index, space) in raw.iter().enumerate() {
                let id = space["id"]
                    .as_str()
                    .filter(|s| !s.is_empty())
                    .map_or_else(|| format!("@space-{index}"), str::to_owned);
                desktop_spaces.entry(id).or_insert(space);
            }
        }
        let mut spaces = Vec::new();
        for workspace in &model.workspaces {
            let location = &projection.spaces[&workspace.workspace_id];
            if location.key.machine.is_some() {
                continue;
            }
            let mut item = Space {
                id: location.space.clone(),
                title: match desktop_spaces.get(location.space.as_str()) {
                    Some(space) if !location.virtual_space => workspace_title(space),
                    _ => title(&workspace.label),
                },
                shared: !location.virtual_space,
                tabs: vec![],
            };
            for tab in tabs_by_space
                .remove(&workspace.workspace_id)
                .unwrap_or_default()
            {
                let raw = &projection.tabs[&tab.tab_id];
                let mut panes = vec![];
                for pane in panes_by_tab.remove(&tab.tab_id).unwrap_or_default() {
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
                        agent: pane
                            .display_agent
                            .as_deref()
                            .or(pane.agent.as_deref())
                            .map(title)
                            .filter(|s| !s.trim().is_empty()),
                        status: pane.agent_status,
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
                    item.shared &= !raw.virtual_tab;
                    item.tabs.push(Tab {
                        id: raw.tab.clone(),
                        title: name,
                        panes,
                    });
                }
            }
            if !item.tabs.is_empty() {
                spaces.push(item);
            }
        }
        let selected = spaces
            .iter()
            .find(|s| s.id == space)
            .or_else(|| spaces.first().filter(|_| initial));
        Ok(Self {
            space: selected.map_or_else(|| space.to_owned(), |s| s.id.clone()),
            version: docs.get(&document_key()).map_or(0, |d| d.version),
            spaces,
        })
    }

    fn current(&self) -> Option<&Space> {
        self.spaces.iter().find(|s| s.id == self.space)
    }

    pub fn shared(&self) -> bool {
        self.current().is_some_and(|s| s.shared)
    }

    pub fn contains(&self, target: &Focus) -> bool {
        let Some(space) = self.spaces.iter().find(|s| s.id == target.space) else {
            return false;
        };
        space.tabs.iter().any(|t| {
            t.id == target.tab
                && t.panes.iter().any(|p| {
                    p.id == target.pane
                        && p.terminal == target.terminal
                        && p.created == target.created
                })
        })
    }

    pub fn after_exit(&self, closed: &Focus, next: &Self) -> Option<Focus> {
        if self.space != closed.space || next.space != closed.space {
            return None;
        }
        let tabs = &self.current()?.tabs;
        let index = tabs.iter().position(|tab| tab.id == closed.tab)?;
        let panes = &tabs[index].panes;
        let at = panes.iter().position(|pane| pane.id == closed.pane)?;
        // Use the old order, but only select identities still present in the new layout.
        let surviving = |tab: &Tab, pane: &Pane| {
            let focus = Focus {
                space: self.space.clone(),
                tab: tab.id.clone(),
                pane: pane.id.clone(),
                terminal: pane.terminal.clone(),
                created: pane.created,
            };
            next.contains(&focus).then_some(focus)
        };
        panes[..at]
            .iter()
            .rev()
            .chain(&panes[at + 1..])
            .find_map(|pane| surviving(&tabs[index], pane))
            .or_else(|| {
                tabs[..index]
                    .iter()
                    .rev()
                    .chain(&tabs[index + 1..])
                    .find_map(|tab| tab.panes.iter().find_map(|pane| surviving(tab, pane)))
            })
    }

    pub fn switch(&mut self, target: &Focus) -> bool {
        if !self.contains(target) {
            return false;
        }
        self.space.clone_from(&target.space);
        true
    }

    pub fn resolve(&self, hint: &Focus, fallback: bool) -> Option<Focus> {
        if self.space != hint.space && !fallback {
            return None;
        }
        let tabs = &self.current()?.tabs;
        let tab = tabs
            .iter()
            .find(|t| self.space == hint.space && t.id == hint.tab)
            .or_else(|| tabs.first().filter(|_| fallback))?;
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

    pub fn add_workspace(
        &self,
        doc: &Document,
        id: &str,
        name: &str,
        tab: Value,
    ) -> Option<DocSetParams> {
        use herdr_protocol::hc::edits::{Change, Edit};
        if !self.shared() || self.version != doc.version {
            return None;
        }
        let edit = Edit {
            key: document_key(),
            change: Change::AddSpace {
                id: id.into(),
                name: name.into(),
                tab,
            },
        };
        doc.write(edit.key(), edit.apply(&doc.value).ok()?).ok()
    }

    pub fn insert_tab(
        &self,
        doc: &Document,
        after: &str,
        tab: serde_json::Value,
    ) -> Option<DocSetParams> {
        if !self.shared() || self.version != doc.version {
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
        if !self.shared() || version != doc.version || from == to {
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
            {"id":"other","name":"Personal","folder":"/projects/other","tabs":[{"id":"other","root":{"id":"a","content":{"terminal":"t1"}}}]},
            {"id":"work","name":"","folder":"/projects/liseur-sync/","tabs":[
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
    fn unnamed_workspace_uses_the_saved_folder_without_exposing_parent_paths() {
        let (snapshot, docs, hint) = fixture();
        let layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        assert_eq!(layout.current().unwrap().title, "liseur-sync");
        assert_eq!(layout.spaces[0].title, "Personal");
        assert_eq!(
            workspace_title(&json!({"folder":"/projects/other"})),
            "other"
        );
        assert_eq!(workspace_title(&json!({"name":" ", "folder":"/"})), "");
        assert_eq!(
            workspace_title(&json!({"name":"\x07", "folder":"/projects/other"})),
            "other"
        );
    }

    #[test]
    fn virtual_workspace_keeps_its_protocol_label() {
        let (snapshot, _, hint) = fixture();
        let layout = Layout::read(&snapshot, &Documents::default(), &hint.space, true).unwrap();
        assert_eq!(layout.current().unwrap().title, "Terminals");
    }

    #[test]
    fn new_tab_preserves_unknown_fields_and_workspace_navigation_is_local() {
        let (snapshot, docs, hint) = fixture();
        let layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        let focus = layout.resolve(&hint, false).unwrap();
        assert_eq!(layout.spaces[0].title, "Personal");
        assert_eq!(focus.terminal, "t4");
        let doc = docs.get(&document_key()).unwrap();
        let new = layout.insert_tab(doc, "edit", json!({"id":"new"})).unwrap();
        assert_eq!(new.value["spaces"][1]["tabs"][0]["extra"], 42);
        assert_eq!(new.value["spaces"][1]["tabs"][1]["id"], "new");
        assert!(layout.insert_tab(doc, "missing", json!({})).is_none());
    }

    #[test]
    fn new_workspace_preserves_the_document_and_requires_a_fresh_revision() {
        let (snapshot, docs, hint) = fixture();
        let mut layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        let doc = docs.get(&document_key()).unwrap();
        let tab = herdr_protocol::hc::edits::terminal_tab("new", "", "p", "t5");
        let write = layout
            .add_workspace(doc, "dev", "Dev tools", tab.clone())
            .unwrap();
        assert_eq!(
            write.value["spaces"][2],
            json!({"id":"dev","name":"Dev tools","tabs":[tab]})
        );
        assert_eq!(write.value["spaces"][1], doc.value["spaces"][1]);
        assert_eq!(write.value["extra"], doc.value["extra"]);
        assert_eq!(layout.space, "work");
        assert!(
            layout
                .add_workspace(doc, "work", "Duplicate", tab.clone())
                .is_none()
        );
        layout.version += 1;
        assert!(layout.add_workspace(doc, "dev", "Dev tools", tab).is_none());
    }

    #[test]
    fn consecutive_exits_walk_left_even_with_a_live_tab_on_the_right() {
        let (snapshot, docs, hint) = fixture();
        let read = || {
            let mut layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
            let right = layout.spaces[0].tabs.pop().unwrap();
            layout.spaces[1].tabs.push(right);
            layout
        };
        let before = read();
        let closed = before.resolve(&hint, false).unwrap();
        let mut first = read();
        first.spaces[1].tabs[1].panes.pop();
        let sibling = before.after_exit(&closed, &first).unwrap();
        let mut second = read();
        second.spaces[1].tabs.remove(1);
        assert_eq!(first.after_exit(&sibling, &second).unwrap().terminal, "t2");
    }

    #[test]
    fn exit_prefers_siblings_then_left_then_right_without_crossing_workspaces() {
        let (snapshot, docs, hint) = fixture();
        let read = || Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        let before = read();
        let closed = before.resolve(&hint, false).unwrap();
        let mut next = read();
        let work = next.spaces.iter_mut().find(|s| s.id == "work").unwrap();
        work.tabs[1].panes.pop();
        assert_eq!(before.after_exit(&closed, &next).unwrap().terminal, "t3");
        next.spaces
            .iter_mut()
            .find(|s| s.id == "work")
            .unwrap()
            .tabs
            .pop();
        let left = before.after_exit(&closed, &next).unwrap();
        assert_eq!(left.terminal, "t2");
        let mut right = read();
        right
            .spaces
            .iter_mut()
            .find(|s| s.id == "work")
            .unwrap()
            .tabs
            .remove(0);
        assert_eq!(before.after_exit(&left, &right).unwrap().terminal, "t3");
        let work = next.spaces.iter_mut().find(|s| s.id == "work").unwrap();
        work.tabs[0].panes[0].created += 1;
        assert!(before.after_exit(&closed, &next).is_none());
        next.spaces.retain(|s| s.id != "work");
        assert!(before.after_exit(&closed, &next).is_none());
    }

    #[test]
    fn switch_requires_the_live_pane_in_the_requested_workspace() {
        let (snapshot, docs, hint) = fixture();
        let mut layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        let mut target = Focus {
            space: "other".into(),
            tab: "other".into(),
            pane: "a".into(),
            terminal: "t1".into(),
            created: 9,
        };
        assert!(!layout.switch(&target));
        target.created = 1;
        target.space = "work".into();
        assert!(!layout.switch(&target));
        assert_eq!(layout.space, "work");
        target.space = "other".into();
        assert!(layout.switch(&target));
        assert_eq!(layout.resolve(&target, false), Some(target));
        assert_eq!(layout.space, "other");
    }

    #[test]
    fn desktop_focus_is_scoped_to_workspace_and_reconnect_never_substitutes_a_pane() {
        let (snapshot, docs, hint) = fixture();
        let layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        assert_eq!(layout.current().unwrap().tabs.len(), 2);
        assert_eq!(layout.current().unwrap().tabs[1].title, "tests");
        assert_eq!(layout.current().unwrap().tabs[1].panes[1].title, "shell4");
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
                .current()
                .is_none()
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
