use herdr_protocol::hc::{
    documents::{APP_DOCUMENT, Document, Documents},
    events::{DocumentKey, Snapshot},
    generated::{DocSetParams, Terminal},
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

#[derive(Clone, Serialize, PartialEq, Debug)]
pub struct Pane {
    pub agent: Option<String>,
    pub status: herdr_protocol::control::HerdrAgentStatus,
    pub id: String,
    pub title: String,
    pub cwd: Option<String>,
    pub terminal: String,
    pub created: u64,
}

#[derive(Clone, Serialize, PartialEq, Debug)]
pub struct Tab {
    pub id: String,
    pub title: String,
    pub panes: Vec<Pane>,
}

#[derive(Clone, Default, Serialize, PartialEq, Debug)]
pub struct Layout {
    pub space: String,
    pub version: u64,
    pub spaces: Vec<Space>,
}

#[derive(Clone, Serialize, PartialEq, Debug)]
pub struct Space {
    pub id: String,
    pub title: String,
    pub tabs: Vec<Tab>,
    pub shared: bool,
    pub folder: Option<String>,
}

pub(super) fn title(raw: &str) -> String {
    raw.chars().filter(|c| !c.is_control()).take(160).collect()
}

pub(super) fn pane_cwd(terminal: &Terminal) -> Option<String> {
    terminal
        .foreground
        .iter()
        .map(|f| &f.cwd)
        .chain([&terminal.cwd])
        .find(|path| path.starts_with('/') && path.len() <= 4096)
        .cloned()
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
            let desktop = desktop_spaces
                .get(location.space.as_str())
                .filter(|_| !location.virtual_space);
            let mut item = Space {
                id: location.space.clone(),
                title: match desktop {
                    Some(space) => workspace_title(space),
                    _ => title(&workspace.label),
                },
                folder: desktop
                    .and_then(|s| s["folder"].as_str())
                    .map(str::to_owned),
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
                        cwd: pane_cwd(t),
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
            // Empty desktop workspaces can receive a tab, but cannot be focused.
            if !item.tabs.is_empty()
                || desktop_spaces
                    .get(location.space.as_str())
                    .is_some_and(|s| s["tabs"].as_array().is_some_and(Vec::is_empty))
            {
                spaces.push(item);
            }
        }
        let selected = spaces
            .iter()
            .find(|s| s.id == space && !s.tabs.is_empty())
            .or_else(|| spaces.iter().find(|s| initial && !s.tabs.is_empty()));
        Ok(Self {
            space: selected.map_or_else(|| space.to_owned(), |s| s.id.clone()),
            version: docs.get(&document_key()).map_or(0, |d| d.version),
            spaces,
        })
    }

    pub(super) fn current(&self) -> Option<&Space> {
        self.spaces.iter().find(|s| s.id == self.space)
    }

    pub fn shared(&self) -> bool {
        self.current().is_some_and(|s| s.shared)
    }

    pub fn has_agent(&self, target: &Focus) -> bool {
        self.spaces
            .iter()
            .filter(|s| s.id == target.space)
            .flat_map(|s| &s.tabs)
            .filter(|t| t.id == target.tab)
            .flat_map(|t| &t.panes)
            .any(|p| {
                p.id == target.pane
                    && p.terminal == target.terminal
                    && p.created == target.created
                    && p.agent.is_some()
            })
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

    pub fn resume_if_empty(&mut self, previous: &Self, recent: Option<&Focus>) -> Option<Focus> {
        if self.current().is_some_and(|s| !s.tabs.is_empty()) {
            return None;
        }
        if let Some(focus) = recent
            && self.switch(focus)
        {
            return Some(focus.clone());
        }
        let live = |id: &str| self.spaces.iter().any(|s| s.id == id && !s.tabs.is_empty());
        let neighbor = previous
            .spaces
            .iter()
            .position(|s| s.id == self.space)
            .and_then(|i| {
                previous.spaces[..i]
                    .iter()
                    .rev()
                    .chain(&previous.spaces[i + 1..])
                    .find(|s| live(&s.id))
            });
        let destination = neighbor.or_else(|| self.spaces.iter().find(|s| !s.tabs.is_empty()))?;
        self.space = destination.id.clone();
        self.resolve(&Focus::default(), true)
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

    // A missing projection can also mean a layout we don't understand.
    pub fn can_start_first(&self, doc: &Document) -> bool {
        self.version == doc.version
            && self.spaces.is_empty()
            && (doc.value.is_null() || doc.value["spaces"].as_array().is_some_and(Vec::is_empty))
    }

    // An explicit create can append alongside empty spaces and finished tabs.
    pub fn can_add_workspace(&self, doc: &Document) -> bool {
        self.version == doc.version
            && (doc.value.is_null() || doc.value["spaces"].is_array())
            && (self.shared() || !self.spaces.iter().any(|s| s.shared && !s.tabs.is_empty()))
    }

    pub fn add_workspace(
        &self,
        doc: &Document,
        id: &str,
        name: &str,
        tab: Value,
        folder: Option<String>,
    ) -> Option<DocSetParams> {
        use herdr_protocol::hc::edits::{Change, Edit};
        if !self.can_add_workspace(doc) {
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
        let mut value = edit.apply(&doc.value).ok()?;
        if let Some(folder) = folder {
            value["spaces"].as_array_mut()?.last_mut()?["folder"] = Value::String(folder);
        }
        doc.write(edit.key(), value).ok()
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

    pub fn close_tab(
        &self,
        doc: &Document,
        version: u64,
        confirmed: &[Focus],
    ) -> Option<DocSetParams> {
        use herdr_protocol::hc::edits::{Change, Edit};
        use projection::{SpaceLocation, TabLocation};

        let first = confirmed.first()?;
        let tab = self.current()?.tabs.iter().find(|t| t.id == first.tab)?;
        if !self.shared()
            || version != self.version
            || version != doc.version
            || tab.panes.len() != confirmed.len()
            || !tab.panes.iter().zip(confirmed).all(|(pane, f)| {
                f.space == self.space
                    && f.tab == tab.id
                    && f.pane == pane.id
                    && f.terminal == pane.terminal
                    && f.created == pane.created
            })
        {
            return None;
        }
        let edit = Edit {
            key: document_key(),
            change: Change::RemoveTab {
                tab: TabLocation {
                    space: SpaceLocation {
                        key: document_key(),
                        space: self.space.clone(),
                        virtual_space: false,
                    },
                    tab: tab.id.clone(),
                    virtual_tab: false,
                },
            },
        };
        // The phone projection omits non-terminal, remote and finished panes.
        // Only remove a tab whose entire tree belongs to the confirmed shells.
        let mut remaining: HashMap<_, _> = confirmed
            .iter()
            .map(|p| (p.terminal.as_str(), p.pane.as_str()))
            .collect();
        if remaining.len() != confirmed.len() {
            return None;
        }
        for space in doc.value["spaces"].as_array()? {
            for raw in space["tabs"].as_array()? {
                let closing = space["id"] == first.space && raw["id"] == first.tab;
                let mut stack = vec![&raw["root"]];
                while let Some(node) = stack.pop() {
                    let terminal = node.pointer("/content/terminal").and_then(Value::as_str);
                    let children = node["children"].as_array();
                    if closing {
                        if children.is_none_or(Vec::is_empty) {
                            if remaining.remove(terminal?)? != node["id"].as_str()? {
                                return None;
                            }
                        } else if !node["content"].is_null() {
                            return None;
                        }
                    } else if terminal.is_some_and(|t| confirmed.iter().any(|f| f.terminal == t)) {
                        return None;
                    }
                    if let Some(children) = children {
                        stack.extend(children);
                    }
                }
            }
        }
        if !remaining.is_empty() {
            return None;
        }
        doc.write(edit.key(), edit.apply(&doc.value).ok()?).ok()
    }

    pub fn transfer(
        &self,
        doc: &Document,
        version: u64,
        source: &Focus,
        destination: &str,
    ) -> Option<DocSetParams> {
        use herdr_protocol::hc::edits::{Change, Edit};
        use projection::{SpaceLocation, TabLocation};
        if version != self.version
            || version != doc.version
            || !self.shared()
            || source.space != self.space
            || !self.contains(source)
            || !self.spaces.iter().any(|s| s.id == destination && s.shared)
        {
            return None;
        }
        let location = |space: &str| SpaceLocation {
            key: document_key(),
            space: space.to_owned(),
            virtual_space: false,
        };
        let edit = Edit {
            key: document_key(),
            change: Change::MoveTab {
                tab: TabLocation {
                    space: location(&source.space),
                    tab: source.tab.clone(),
                    virtual_tab: false,
                },
                destination: location(destination),
            },
        };
        doc.write(edit.key(), edit.apply(&doc.value).ok()?).ok()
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

    pub fn rename_workspace(
        &self,
        doc: &Document,
        version: u64,
        space: &str,
        name: &str,
    ) -> Option<DocSetParams> {
        use herdr_protocol::hc::edits::{Change, Edit};
        use projection::SpaceLocation;
        if version != self.version
            || version != doc.version
            || !self.spaces.iter().any(|s| s.id == space && s.shared)
        {
            return None;
        }
        let edit = Edit {
            key: document_key(),
            change: Change::RenameSpace {
                space: SpaceLocation {
                    key: document_key(),
                    space: space.to_owned(),
                    virtual_space: false,
                },
                name: name.to_owned(),
            },
        };
        doc.write(edit.key(), edit.apply(&doc.value).ok()?).ok()
    }

    pub fn rename_tab(
        &self,
        doc: &Document,
        version: u64,
        space: &str,
        tab: &str,
        name: &str,
    ) -> Option<DocSetParams> {
        use herdr_protocol::hc::edits::{Change, Edit};
        use projection::{SpaceLocation, TabLocation};
        if version != self.version
            || version != doc.version
            || !self
                .spaces
                .iter()
                .find(|s| s.id == space && s.shared)
                .is_some_and(|s| s.tabs.iter().any(|t| t.id == tab))
        {
            return None;
        }
        let edit = Edit {
            key: document_key(),
            change: Change::RenameTab {
                tab: TabLocation {
                    space: SpaceLocation {
                        key: document_key(),
                        space: space.to_owned(),
                        virtual_space: false,
                    },
                    tab: tab.to_owned(),
                    virtual_tab: false,
                },
                name: name.to_owned(),
            },
        };
        doc.write(edit.key(), edit.apply(&doc.value).ok()?).ok()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn fixture() -> (Snapshot, Documents, Focus) {
        let terms:Vec<_>=(1..=4).map(|id|json!({
            "address":format!("t{id}"),"argv":["sh"],"cols":80,"rows":24,"created_ms":1,
            "labels":{},"cwd":format!("/work/{id}"),"screen":"normal","state":"live","title":format!("shell{id}"),
            "foreground": (id == 4).then(|| json!({"pid":42,"argv":["sh"],"name":"sh","cwd":"/work/my repo"}))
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
    fn split_panes_have_independent_directories_and_prefer_the_foreground() {
        let (snapshot, docs, hint) = fixture();
        let layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        let panes = &layout.current().unwrap().tabs[1].panes;
        assert_eq!(panes[0].cwd.as_deref(), Some("/work/3"));
        assert_eq!(panes[1].cwd.as_deref(), Some("/work/my repo"));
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
    fn first_workspace_requires_an_empty_desktop_and_no_live_shells() {
        let empty = Snapshot::new(serde_json::from_value(json!({"seq":1,"terminals":[]})).unwrap())
            .unwrap();
        let (live, _, _) = fixture();
        for value in [Value::Null, json!({"spaces":[], "extra":true})] {
            let mut docs = Documents::default();
            let doc = Document { value, version: 3 };
            docs.apply(document_key(), doc.clone()).unwrap();
            let layout = Layout::read(&empty, &docs, "deleted", true).unwrap();
            assert!(layout.can_start_first(&doc));
            let tab = herdr_protocol::hc::edits::terminal_tab("t", "", "p", "t1");
            let write = layout
                .add_workspace(&doc, "s", "Home", tab, Some("/home/test".into()))
                .unwrap();
            assert_eq!(write.version, 3);
            assert_eq!(write.value["spaces"][0]["folder"], "/home/test");
            assert_eq!(
                write.value["spaces"][0]["tabs"][0]["root"]["content"]["terminal"],
                "t1"
            );
            assert_eq!(write.value["extra"], doc.value["extra"]);
            let virtual_space = Layout::read(&live, &docs, "", true).unwrap();
            assert!(!virtual_space.can_start_first(&doc));
            assert!(virtual_space.can_add_workspace(&doc));
            assert!(!layout.can_start_first(&Document { version: 4, ..doc }));
        }
        let layout = Layout::default();
        for value in [json!({}), json!({"spaces":null})] {
            let doc = Document { value, version: 0 };
            assert!(!layout.can_start_first(&doc));
            assert!(!layout.can_add_workspace(&doc));
        }
    }

    #[test]
    fn new_workspace_preserves_the_document_and_requires_a_fresh_revision() {
        let (snapshot, docs, hint) = fixture();
        let mut layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        let doc = docs.get(&document_key()).unwrap();
        let tab = herdr_protocol::hc::edits::terminal_tab("new", "", "p", "t5");
        let write = layout
            .add_workspace(doc, "dev", "Dev tools", tab.clone(), None)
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
                .add_workspace(doc, "work", "Duplicate", tab.clone(), None)
                .is_none()
        );
        layout.version += 1;
        assert!(
            layout
                .add_workspace(doc, "dev", "Dev tools", tab, None)
                .is_none()
        );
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
    fn exit_prefers_siblings_then_left_then_right_within_workspace() {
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
    fn empty_workspace_returns_to_recent_live_pane_or_neighbor() {
        let (snapshot, docs, hint) = fixture();
        let before = Layout::read(&snapshot, &docs, "other", true).unwrap();
        let mut next = Layout::read(&snapshot, &docs, "work", true).unwrap();
        let recent = next.resolve(&hint, false).unwrap();
        next.space = "other".into();
        assert!(next.resume_if_empty(&before, Some(&recent)).is_none());
        next.spaces[0].tabs.clear();
        assert_eq!(
            next.resume_if_empty(&before, Some(&recent)),
            Some(recent.clone())
        );
        assert_eq!(next.space, "work");
        next.space = "other".into();
        next.spaces.remove(0);
        let stale = Focus {
            created: 9,
            ..recent
        };
        assert_eq!(
            next.resume_if_empty(&before, Some(&stale))
                .unwrap()
                .terminal,
            "t2"
        );
        next.spaces.clear();
        assert!(next.resume_if_empty(&before, None).is_none());
    }

    #[test]
    fn transfer_moves_the_whole_split_and_rejects_stale_or_invalid_targets() {
        let (snapshot, docs, hint) = fixture();
        let layout = Layout::read(&snapshot, &docs, &hint.space, true).unwrap();
        let mut source = layout.resolve(&hint, false).unwrap();
        let doc = docs.get(&document_key()).unwrap();
        let moved = layout.transfer(doc, 5, &source, "other").unwrap();
        assert_eq!(moved.version, 5);
        assert_eq!(
            moved.value["spaces"][0]["tabs"][1],
            doc.value["spaces"][1]["tabs"][1]
        );
        assert_eq!(
            moved.value["spaces"][1]["tabs"].as_array().unwrap().len(),
            1
        );
        assert_eq!(moved.value["spaces"][1]["tabs"][0]["extra"], 42);
        assert_eq!(moved.value["extra"], doc.value["extra"]);
        assert!(layout.transfer(doc, 4, &source, "other").is_none());
        assert!(layout.transfer(doc, 5, &source, "work").is_none());
        assert!(layout.transfer(doc, 5, &source, "missing").is_none());
        source.created += 1;
        assert!(layout.transfer(doc, 5, &source, "other").is_none());
    }

    #[test]
    fn closing_a_split_tab_requires_every_confirmed_terminal() {
        let (snapshot, docs, hint) = fixture();
        let layout = Layout::read(&snapshot, &docs, "work", true).unwrap();
        let doc = docs.get(&document_key()).unwrap();
        let mut panes = ["c", "d"].map(|id| {
            layout
                .resolve(
                    &Focus {
                        pane: id.into(),
                        ..hint.clone()
                    },
                    false,
                )
                .unwrap()
        });
        let write = layout.close_tab(doc, 5, &panes).unwrap();
        assert_eq!(write.value["spaces"][0], doc.value["spaces"][0]);
        assert_eq!(
            write.value["spaces"][1]["tabs"],
            json!([doc.value["spaces"][1]["tabs"][0]])
        );
        assert!(layout.close_tab(doc, 4, &panes).is_none());
        assert!(layout.close_tab(doc, 5, &panes[..1]).is_none());
        for content in [
            json!({"terminal":"remote/t7"}),
            json!({"terminal":"t3"}),
            json!({"editor":"notes"}),
        ] {
            let mut hidden = doc.clone();
            hidden.value["spaces"][1]["tabs"][1]["root"]["children"]
                .as_array_mut()
                .unwrap()
                .push(json!({"id":"extra","content":content}));
            assert!(layout.close_tab(&hidden, 5, &panes).is_none());
        }
        let mut shared = doc.clone();
        shared.value["spaces"][0]["tabs"][0]["root"]["content"]["terminal"] = json!("t4");
        assert!(layout.close_tab(&shared, 5, &panes).is_none());
        panes[1].created += 1;
        assert!(layout.close_tab(doc, 5, &panes).is_none());
    }

    #[test]
    fn moving_the_only_tab_keeps_an_empty_destination_for_the_return_trip() {
        let (snapshot, docs, _) = fixture();
        let layout = Layout::read(&snapshot, &docs, "other", true).unwrap();
        let mut source = layout.resolve(&Focus::default(), true).unwrap();
        let moved = layout
            .transfer(docs.get(&document_key()).unwrap(), 5, &source, "work")
            .unwrap();
        let mut updated = Documents::default();
        updated
            .apply(
                document_key(),
                Document {
                    value: moved.value,
                    version: 6,
                },
            )
            .unwrap();
        let next = Layout::read(&snapshot, &updated, "other", true).unwrap();
        assert_eq!(next.space, "work");
        source.space = "work".into();
        assert!(
            next.transfer(updated.get(&document_key()).unwrap(), 6, &source, "other")
                .is_some()
        );
    }

    #[test]
    fn renaming_workspace_and_tab_requires_shared_space_and_current_version() {
        let (snapshot, docs, _) = fixture();
        let layout = Layout::read(&snapshot, &docs, "work", true).unwrap();
        let doc = docs.get(&document_key()).unwrap();
        let renamed_space = layout.rename_workspace(doc, 5, "work", "Renamed").unwrap();
        assert_eq!(renamed_space.value["spaces"][1]["name"], "Renamed");
        assert!(layout.rename_workspace(doc, 4, "work", "Stale").is_none());
        assert!(layout.rename_workspace(doc, 5, "missing", "Nope").is_none());
        let renamed_tab = layout.rename_tab(doc, 5, "work", "edit", "Build").unwrap();
        assert_eq!(renamed_tab.value["spaces"][1]["tabs"][0]["name"], "Build");
        assert!(layout.rename_tab(doc, 4, "work", "edit", "Stale").is_none());
        assert!(layout.rename_tab(doc, 5, "work", "missing", "Nope").is_none());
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
