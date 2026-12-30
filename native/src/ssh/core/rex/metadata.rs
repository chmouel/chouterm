use super::super::{
    CoreAlert, MAX_CORE_ALERTS, MAX_NOTIFICATION_BODY, MAX_NOTIFICATION_TITLE,
    sanitize_notification_text,
};
use super::{TERMINAL, title};
use herdr_protocol::control::HerdrAgentStatus as Status;
use serde_json::Value;
use std::collections::{BTreeMap, HashMap, VecDeque};

#[derive(Default)]
pub(super) struct Metadata {
    pub blocks: HashMap<String, Block>,
    pub changed: bool,
    pending: VecDeque<(Option<String>, CoreAlert)>,
}

#[derive(Default)]
pub(super) struct Block {
    pub title: Option<String>,
    reports: Option<BTreeMap<String, Status>>,
}

fn status(record: &Value) -> Status {
    match record["state"].as_str() {
        Some("blocked" | "error") => Status::Blocked,
        Some("done") => Status::Done,
        Some("working") => Status::Working,
        _ => Status::Idle,
    }
}

impl Block {
    pub fn seed(&mut self, method: &str, data: &Value) {
        match method {
            "title" => self.title = Some(title(data["title"].as_str().unwrap_or_default())),
            "program_status" => {
                let mut reports = BTreeMap::new();
                for record in data["records"].as_array().into_iter().flatten() {
                    let id = record["id"].as_str().unwrap_or_default();
                    reports.insert(id.to_owned(), status(record));
                }
                self.reports = Some(reports);
            }
            _ => {}
        }
    }

    pub fn status(&self) -> Status {
        self.reports
            .iter()
            .flat_map(|reports| reports.values())
            .copied()
            .max_by_key(|s| match s {
                Status::Blocked => 3,
                Status::Working => 2,
                Status::Done => 1,
                _ => 0,
            })
            .unwrap_or(Status::Unknown)
    }
}

impl Metadata {
    pub fn event(&mut self, event: &Value) {
        if event["creator_name"] != TERMINAL {
            return;
        }
        let Some(id) = event["block_id"].as_str() else {
            return;
        };
        let Some(block) = self.blocks.get_mut(id) else {
            return;
        };
        let data = &event["payload"];
        let (key, kind, title_text, message) = match event["name"].as_str() {
            Some("title_changed") => {
                let Some(current) = &mut block.title else {
                    return;
                };
                let next = title(data["title"].as_str().unwrap_or_default());
                if *current != next {
                    *current = next;
                    self.changed = true;
                }
                return;
            }
            Some("program_status_removed") => {
                for key in data["ids"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(Value::as_str)
                {
                    self.changed |= block
                        .reports
                        .as_mut()
                        .is_some_and(|reports| reports.remove(key).is_some());
                    self.pending
                        .retain(|(k, a)| a.terminal != id || k.as_deref() != Some(key));
                }
                return;
            }
            Some("program_status_changed") => {
                let Some(key) = data["id"].as_str() else {
                    return;
                };
                let record = &data["record"];
                let next = status(record);
                // Until the initial reply, reports are part of the baseline.
                let Some(reports) = &mut block.reports else {
                    return;
                };
                if reports.insert(key.to_owned(), next) == Some(next) {
                    return;
                }
                self.changed = true;
                self.pending
                    .retain(|(k, a)| a.terminal != id || k.as_deref() != Some(key));
                let (kind, fallback) = match next {
                    Status::Done => ("done", "Agent finished"),
                    Status::Blocked if record["state"] == "error" => ("blocked", "Program failed"),
                    Status::Blocked => (
                        "blocked",
                        match record["kind"].as_str() {
                            Some("permission") => "Permission requested",
                            Some("question") => "Waiting for an answer",
                            Some("auth") => "Authentication required",
                            _ => "Agent needs attention",
                        },
                    ),
                    _ => return,
                };
                let name = record["title"]
                    .as_str()
                    .or_else(|| record["effective_app"].as_str());
                (
                    Some(key.to_owned()),
                    kind,
                    name.unwrap_or_default(),
                    record["msg"]
                        .as_str()
                        .filter(|s| !s.trim().is_empty())
                        .unwrap_or(fallback),
                )
            }
            Some("desktop_notification") => (
                None,
                "terminal",
                data["title"].as_str().unwrap_or_default(),
                data["body"].as_str().unwrap_or_default(),
            ),
            _ => return,
        };
        if self.pending.len() >= MAX_CORE_ALERTS {
            self.pending.pop_front();
        }
        self.pending.push_back((
            key,
            CoreAlert {
                terminal: id.to_owned(),
                created: 0,
                kind,
                title: sanitize_notification_text(title_text, MAX_NOTIFICATION_TITLE),
                message: sanitize_notification_text(message, MAX_NOTIFICATION_BODY),
            },
        ));
        self.changed = true;
    }

    pub fn drain(&mut self) -> Vec<CoreAlert> {
        self.changed = false;
        self.pending
            .drain(..)
            .map(|(_, a)| a)
            .filter(|a| self.blocks.contains_key(&a.terminal))
            .collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn event(name: &str, payload: Value) -> Value {
        json!({"block_id":"hidden","creator_name":TERMINAL,"name":name,"payload":payload})
    }

    #[test]
    fn interleaved_events_wait_for_their_own_snapshot() {
        let mut metadata = Metadata::default();
        metadata.blocks.insert("hidden".into(), Block::default());
        let blocked = event(
            "program_status_changed",
            json!({"id":"","record":{"state":"blocked"}}),
        );
        let renamed = event("title_changed", json!({"title":"editor"}));
        metadata.event(&blocked);
        metadata.event(&renamed);
        assert!(!metadata.changed);
        metadata
            .blocks
            .get_mut("hidden")
            .unwrap()
            .seed("title", &json!({"title":"editor"}));
        metadata.event(&renamed);
        metadata.event(&blocked);
        assert!(!metadata.changed);
        assert!(metadata.drain().is_empty());
        // A failed snapshot still enables subsequent live reports.
        metadata
            .blocks
            .get_mut("hidden")
            .unwrap()
            .seed("program_status", &Value::Null);
        metadata.event(&blocked);
        assert_eq!(metadata.drain().len(), 1);
    }

    #[test]
    fn snapshot_and_repeats_are_silent_but_new_transitions_alert() {
        let mut metadata = Metadata::default();
        let hidden = metadata.blocks.entry("hidden".into()).or_default();
        hidden.seed("program_status", &json!({"records":[{"state":"done"}]}));
        let report = |key: &str, state: &str| {
            event(
                "program_status_changed",
                json!({
                    "id":key, "record":{"state":state,"kind":"permission","title":"Co\u{202e}dex"}
                }),
            )
        };
        metadata.event(&report("", "done"));
        assert!(metadata.drain().is_empty());
        metadata.event(&report("", "working"));
        metadata.event(&report("build", "blocked"));
        metadata.event(&report("build", "blocked"));
        assert_eq!(metadata.blocks["hidden"].status(), Status::Blocked);
        let alerts = metadata.drain();
        assert_eq!(alerts.len(), 1);
        assert_eq!(alerts[0].title, "Codex");
        assert_eq!(alerts[0].message, "Permission requested");
        assert_eq!(alerts[0].terminal, "hidden");
        metadata.event(&report("build", "done"));
        metadata.event(&event("program_status_removed", json!({"ids":["build"]})));
        assert_eq!(metadata.blocks["hidden"].status(), Status::Working);
        assert!(metadata.drain().is_empty());
        metadata.event(&report("", "error"));
        assert_eq!(metadata.drain()[0].message, "Program failed");
        metadata.event(&report("", "done"));
        assert_eq!(metadata.drain()[0].kind, "done");
        metadata.event(&event("desktop_notification", json!({"body":"Finished"})));
        assert_eq!(metadata.drain()[0].kind, "terminal");
    }
}
