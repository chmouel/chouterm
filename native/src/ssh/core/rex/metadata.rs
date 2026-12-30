use super::super::{
    CoreAlert, MAX_CORE_ALERTS, MAX_NOTIFICATION_BODY, MAX_NOTIFICATION_TITLE,
    sanitize_notification_text,
};
use super::{TERMINAL, title};
use herdr_protocol::control::HerdrAgentStatus as Status;
use herdr_protocol::hc::projection::agent_kind;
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
    reports: Option<BTreeMap<String, Report>>,
    foreground: Option<Foreground>,
    pwd: Option<String>,
}

#[derive(Clone, Copy, PartialEq)]
struct Report {
    status: Status,
    agent: Option<&'static str>,
}

#[derive(Default, PartialEq)]
struct Foreground {
    agent: Option<&'static str>,
    cwd: Option<String>,
}

fn agent(name: &str) -> Option<&'static str> {
    let name = name.rsplit(['/', '\\']).next()?.trim().to_ascii_lowercase();
    match name.strip_suffix(".exe").unwrap_or(&name) {
        "codex-raw" | "codex.js" => Some("codex"),
        "claude code" => Some("claude"),
        name => agent_kind(name),
    }
}

fn foreground(process: &Value) -> Foreground {
    let agent = ["script", "invoked_path", "argv0", "name"]
        .iter()
        .find_map(|field| process[field].as_str().and_then(agent));
    let cwd = process["cwd"]
        .as_str()
        .filter(|s| s.starts_with('/') && s.len() <= 4096 && !s.chars().any(char::is_control))
        .map(str::to_owned);
    Foreground { agent, cwd }
}

fn reported_directory(data: &Value) -> &str {
    // Keep OSC 7 file URLs intact for Android's directoryPath decoder.
    data["pwd"]
        .as_str()
        .filter(|s| s.len() <= 4096)
        .unwrap_or_default()
}

fn report(record: &Value) -> Report {
    let status = match record["state"].as_str() {
        Some("blocked" | "error") => Status::Blocked,
        Some("done") => Status::Done,
        Some("working") => Status::Working,
        _ => Status::Idle,
    };
    let agent = record["app"].as_str().and_then(agent);
    Report { status, agent }
}

impl Block {
    pub fn seed(&mut self, method: &str, data: &Value) {
        match method {
            "title" => self.title = Some(title(data["title"].as_str().unwrap_or_default())),
            "process" => self.foreground = Some(foreground(&data["foreground"])),
            "pwd" => self.pwd = Some(reported_directory(data).to_owned()),
            "program_status" => {
                let mut reports = BTreeMap::new();
                for record in data["records"].as_array().into_iter().flatten() {
                    let id = record["id"].as_str().unwrap_or_default();
                    reports.insert(id.to_owned(), report(record));
                }
                self.reports = Some(reports);
            }
            _ => {}
        }
    }

    pub fn cwd(&self) -> Option<&str> {
        self.foreground
            .as_ref()
            .and_then(|p| p.cwd.as_deref())
            .or_else(|| self.pwd.as_deref().filter(|s| !s.is_empty()))
    }

    pub fn agent(&self) -> Option<&'static str> {
        // Rex sends the root record first, followed by its named tasks.
        self.reports
            .iter()
            .flat_map(|reports| reports.values())
            .find_map(|r| r.agent)
            .or_else(|| self.foreground.as_ref()?.agent)
    }

    pub fn status(&self) -> Status {
        self.reports
            .iter()
            .flat_map(|reports| reports.values())
            .map(|r| r.status)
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
            Some("pwd_changed") => {
                let Some(current) = &mut block.pwd else {
                    return;
                };
                let next = reported_directory(data);
                if current != next {
                    next.clone_into(current);
                    self.changed = true;
                }
                return;
            }
            Some("process_changed") => {
                let Some(current) = &mut block.foreground else {
                    return;
                };
                let next = foreground(&data["foreground"]);
                if *current != next {
                    *current = next;
                    self.changed = true;
                }
                return;
            }
            Some("child_exited") => {
                if let Some(process) = &mut block.foreground {
                    self.changed |= std::mem::take(process) != Foreground::default();
                }
                if let Some(reports) = &mut block.reports {
                    self.changed |= !reports.is_empty();
                    reports.clear();
                }
                return;
            }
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
                let next = report(record);
                // Until the initial reply, reports are part of the baseline.
                let Some(reports) = &mut block.reports else {
                    return;
                };
                let previous = reports.insert(key.to_owned(), next);
                self.changed |= previous != Some(next);
                if previous.is_some_and(|old| old.status == next.status) {
                    return;
                }
                self.pending
                    .retain(|(k, a)| a.terminal != id || k.as_deref() != Some(key));
                let (kind, fallback) = match next.status {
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
    fn directory_follows_the_process_and_falls_back_to_the_latest_shell_report() {
        let mut metadata = Metadata::default();
        let block = metadata.blocks.entry("hidden".into()).or_default();
        block.seed("pwd", &json!({"pwd":"/shell"}));
        block.seed("process", &json!({"foreground":{"cwd":"/editor"}}));
        assert_eq!(block.cwd(), Some("/editor"));
        let url = "file://remote/my%20project";
        metadata.event(&event("pwd_changed", json!({"pwd":url})));
        metadata.event(&event(
            "process_changed",
            json!({"foreground":{"cwd":"/new"}}),
        ));
        assert_eq!(metadata.blocks["hidden"].cwd(), Some("/new"));
        metadata.event(&event("process_changed", json!({"foreground":null})));
        assert_eq!(metadata.blocks["hidden"].cwd(), Some(url));
        metadata.event(&event("pwd_changed", json!({"pwd":""})));
        assert_eq!(metadata.blocks["hidden"].cwd(), None);
    }

    #[test]
    fn reported_agent_overrides_the_foreground_until_removed() {
        let mut metadata = Metadata::default();
        let block = metadata.blocks.entry("hidden".into()).or_default();
        block.seed(
            "process",
            &json!({"foreground":{"script":"/tools/codex.js","name":"node"}}),
        );
        assert_eq!(block.agent(), Some("codex"));
        block.seed(
            "program_status",
            &json!({"records":[{"state":"done","app":"Claude Code"}]}),
        );
        assert_eq!(block.agent(), Some("claude"));
        metadata.event(&event(
            "program_status_changed",
            json!({
                "id":"", "record":{"state":"done","app":"pi"}
            }),
        ));
        assert!(metadata.changed);
        assert_eq!(metadata.blocks["hidden"].agent(), Some("pi"));
        assert!(metadata.drain().is_empty());
        metadata.event(&event("program_status_removed", json!({"ids":[""]})));
        assert_eq!(metadata.blocks["hidden"].agent(), Some("codex"));
        for (name, expected) in [
            ("zsh", None),
            ("/bin/opencode", Some("opencode")),
            ("cargo", None),
        ] {
            metadata.event(&event(
                "process_changed",
                json!({"foreground":{"argv0":name}}),
            ));
            assert_eq!(metadata.blocks["hidden"].agent(), expected);
        }
        metadata.event(&event(
            "process_changed",
            json!({"foreground":{"name":"codex-raw"}}),
        ));
        metadata.event(&event("child_exited", json!({})));
        assert_eq!(metadata.blocks["hidden"].agent(), None);
        metadata.drain();
        metadata.event(&event("child_exited", json!({})));
        assert!(!metadata.changed);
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
