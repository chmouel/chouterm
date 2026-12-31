mod metadata;
use super::{
    Core, DEADLINE, Failure, Focus, Input, Layout, PtySize, Result, Selection,
    layout::{Pane, Space, Tab, title},
};
use crate::ssh::Connection;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use futures_util::{SinkExt, StreamExt};
use metadata::{Block, Metadata};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    sync::Arc,
};
use tokio::{
    io::{AsyncRead, AsyncWrite},
    sync::{Mutex, mpsc},
    time::timeout,
};
use tokio_tungstenite::{
    WebSocketStream, client_async,
    tungstenite::{Message, client::IntoClientRequest},
};

const DATA: &str = "rex.data.terminal.v1";
const TERMINAL: &str = "com.superlogical.terminal";
type Socket<S> = WebSocketStream<S>;

async fn connect<S: AsyncRead + AsyncWrite + Unpin>(
    io: S,
    path: &str,
    protocol: &'static str,
) -> Result<Socket<S>> {
    let mut request = format!("ws://127.0.0.1:7297/api/{path}")
        .into_client_request()
        .map_err(|_| Failure::Rex)?;
    request
        .headers_mut()
        .insert("Sec-WebSocket-Protocol", protocol.parse().unwrap());
    let (ws, _) = client_async(request, io).await.map_err(|_| Failure::Rex)?;
    Ok(ws)
}

async fn message<S: AsyncRead + AsyncWrite + Unpin>(ws: &mut Socket<S>) -> Result<Message> {
    loop {
        match ws.next().await {
            Some(Ok(Message::Ping(_) | Message::Pong(_))) => continue,
            Some(Ok(msg @ (Message::Text(_) | Message::Binary(_)))) => return Ok(msg),
            _ => return Err(Failure::Transport),
        }
    }
}

struct Control<S> {
    ws: Socket<S>,
    dirty: bool,
    metadata: Metadata,
    id: u64,
}

impl<S: AsyncRead + AsyncWrite + Unpin> Control<S> {
    async fn receive(&mut self) -> Result<Value> {
        let msg = message(&mut self.ws).await?;
        let v: Value = serde_json::from_slice(&msg.into_data()).map_err(|_| Failure::Rex)?;
        if v["type"] == "event" {
            let event = &v["payload"];
            let event = if event["type"] == "session_event" {
                &event["payload"]["event"]
            } else {
                event
            };
            if event["type"] == "block_event" {
                self.metadata.event(&event["payload"]);
            }
            self.dirty |= matches!(
                event["type"].as_str(),
                Some(
                    "session_created"
                        | "session_destroyed"
                        | "session_moved"
                        | "session_view_changed"
                        | "session_label_changed"
                        | "block_closed"
                        | "window_created"
                        | "window_closed"
                )
            );
        }
        Ok(v)
    }

    async fn call(&mut self, method: &str, payload: Value) -> Result<Value> {
        self.id += 1;
        let id = self.id.to_string();
        let request = json!({"type":"request","id":id,"method":method,"payload":payload});
        timeout(DEADLINE, async {
            self.ws
                .send(Message::text(request.to_string()))
                .await
                .map_err(|_| Failure::Transport)?;
            loop {
                let v = self.receive().await?;
                if v["type"] == "event" {
                    continue;
                }
                if v["type"] != "response" || v["id"] != id || !v["error"].is_null() {
                    return Err(Failure::Rex);
                }
                return Ok(v["payload"].clone());
            }
        })
        .await
        .map_err(|_| Failure::Timeout)?
    }

    async fn layout(&mut self) -> Result<Layout> {
        self.dirty = false;
        let list = self.call("session.list", json!({})).await?;
        let mut layout = Layout::default();
        for session in list["sessions"].as_array().ok_or(Failure::Rex)? {
            let view = self
                .call("session.view", json!({"session_id":session["session_id"]}))
                .await?;
            layout.spaces.push(space(&view)?);
        }
        timeout(DEADLINE, self.load_metadata(&layout))
            .await
            .map_err(|_| Failure::Timeout)??;
        Ok(layout)
    }

    // Pipeline the initial queries for all new blocks. Subsequent updates
    // arrive on the control connection, even for panes without a data stream.
    async fn load_metadata(&mut self, layout: &Layout) -> Result<()> {
        let mut live = HashSet::new();
        let mut pending = HashMap::new();
        for space in &layout.spaces {
            for pane in space.tabs.iter().flat_map(|tab| &tab.panes) {
                let id = pane.id.as_str();
                if !live.insert(id) || self.metadata.blocks.contains_key(id) {
                    continue;
                }
                self.metadata.blocks.insert(id.to_owned(), Block::default());
                for method in ["title", "program_status", "process", "pwd"] {
                    self.id += 1;
                    let request_id = self.id.to_string();
                    let request = json!({"type":"request","id":request_id,"method":format!("{TERMINAL}.{method}"),
                        "payload":{"session_id":space.id,"block_id":id,"args":{}}});
                    pending.insert(request_id, (id, method));
                    self.ws
                        .feed(Message::text(request.to_string()))
                        .await
                        .map_err(|_| Failure::Transport)?;
                }
            }
        }
        self.metadata
            .blocks
            .retain(|id, _| live.contains(id.as_str()));
        self.ws.flush().await.map_err(|_| Failure::Transport)?;
        while !pending.is_empty() {
            let response = self.receive().await?;
            if response["type"] == "event" {
                continue;
            }
            if response["type"] != "response" {
                return Err(Failure::Rex);
            }
            let request_id = response["id"].as_str().ok_or(Failure::Rex)?;
            let (id, method) = pending.remove(request_id).ok_or(Failure::Rex)?;
            // An unsupported query has no payload. Start from an empty baseline
            // so that later events for the field still work.
            self.metadata
                .blocks
                .get_mut(id)
                .unwrap()
                .seed(method, &response["payload"]);
        }
        Ok(())
    }

    async fn move_window(
        &mut self,
        session: &str,
        window: &str,
        before: Option<&str>,
    ) -> Result<()> {
        self.call(
            "session.move_window",
            json!({"session_id":session,"window_id":window,"before_window_id":before}),
        )
        .await?;
        Ok(())
    }

    async fn resize(&mut self, f: &Focus, size: PtySize) -> Result<()> {
        let args = json!({
            "columns": size.cols, "rows": size.rows,
            "cell_width_px": size.width / size.cols.max(1),
            "cell_height_px": size.height / size.rows.max(1),
        });
        self.call(
            "com.superlogical.terminal.resize",
            json!({
                "session_id": f.space, "block_id": f.pane, "args": args,
            }),
        )
        .await?;
        Ok(())
    }

    async fn write(&mut self, f: &Focus, mut text: &str) -> Result<()> {
        while !text.is_empty() {
            // JSON can expand a single control character to six bytes.
            let (chunk, rest) = text.split_at(text.floor_char_boundary(8192));
            self.call(
                "com.superlogical.terminal.write",
                json!({"session_id":f.space,"block_id":f.pane,"args":{"data":chunk}}),
            )
            .await?;
            text = rest;
        }
        Ok(())
    }

    async fn attach(
        &mut self,
        f: &Focus,
        size: PtySize,
        io: S,
    ) -> Result<(Socket<S>, Records, Vec<u8>, Vec<u8>)> {
        self.call("session.attach", json!({"session_id":f.space}))
            .await?;
        self.call(
            "session.own_block",
            json!({"session_id":f.space,"block_ids":[f.pane],"mode":"take"}),
        )
        .await?;
        self.resize(f, size).await?;
        let reply = self
            .call(
                "data.connect",
                json!({
                    "session_id": f.space, "block_id": f.pane,
                    "data_ref_id": "terminal", "subprotocol": DATA,
                }),
            )
            .await?;
        let ticket = reply["ticket"].as_str().ok_or(Failure::Rex)?;
        let mut hello = vec![1];
        URL_SAFE_NO_PAD
            .decode_vec(ticket.trim_end_matches('='), &mut hello)
            .map_err(|_| Failure::Rex)?;
        if hello.len() != 17 {
            return Err(Failure::Rex);
        }
        let mut ws = connect(io, "data", DATA).await?;
        ws.send(Message::binary(hello))
            .await
            .map_err(|_| Failure::Rex)?;
        let welcome = message(&mut ws).await?.into_data();
        if welcome.len() != 32 || welcome[0] != 0x81 {
            return Err(Failure::Rex);
        }
        let nonce = u64::from_le_bytes(welcome[24..].try_into().unwrap());
        let mut bytes = vec![3];
        let mut pos = 10;
        loop {
            let msg = message(&mut ws).await?.into_data();
            if bytes.len() + msg.len() > 128 * 1024 * 1024 {
                return Err(Failure::Rex);
            }
            bytes.extend_from_slice(&msg);
            if let Some(end) = snapshot_end(&bytes[1..], &mut pos)? {
                let tail = bytes.split_off(end + 1);
                return Ok((ws, Records::new(nonce), bytes, tail));
            }
        }
    }
}

// GHOSTSNP begins with magic and version, followed by little-endian tag, length, CRC and payload.
fn snapshot_end(bytes: &[u8], pos: &mut usize) -> Result<Option<usize>> {
    if bytes.len() < 10 {
        return Ok(None);
    }
    if !bytes.starts_with(b"GHOSTSNP") {
        return Err(Failure::Rex);
    }
    while bytes.len() >= *pos + 10 {
        let h = &bytes[*pos..];
        let len = u32::from_le_bytes(h[2..6].try_into().unwrap()) as usize;
        if len > 64 * 1024 * 1024 {
            return Err(Failure::Rex);
        }
        if h.len() < 10 + len {
            break;
        }
        *pos += 10 + len;
        if h[..2] == [6, 0] {
            return Ok(Some(*pos));
        }
    }
    Ok(None)
}

fn space(view: &Value) -> Result<Space> {
    fn id(v: &Value) -> Result<String> {
        v.as_str()
            .filter(|s| !s.is_empty())
            .map(String::from)
            .ok_or(Failure::Rex)
    }
    fn label(v: &Value) -> String {
        title(v["label"].as_str().unwrap_or_default())
    }
    let mut tabs = Vec::new();
    let windows = match &view["windows"] {
        Value::Null => &[][..],
        Value::Array(windows) => windows.as_slice(),
        _ => return Err(Failure::Rex),
    };
    for w in windows {
        let mut panes = Vec::new();
        for layer in w["layers"].as_array().ok_or(Failure::Rex)? {
            for b in layer["blocks"].as_array().ok_or(Failure::Rex)? {
                if b["creator_name"] != TERMINAL {
                    continue;
                }
                let block = id(&b["block_id"])?;
                panes.push(Pane {
                    id: block.clone(),
                    terminal: block,
                    created: 0,
                    title: label(b),
                    cwd: None,
                    agent: None,
                    status: herdr_protocol::control::HerdrAgentStatus::Unknown,
                });
            }
        }
        if !panes.is_empty() {
            tabs.push(Tab {
                id: id(&w["window_id"])?,
                title: label(w),
                panes,
            })
        }
    }
    Ok(Space {
        id: id(&view["session_id"])?,
        title: label(view),
        tabs,
        shared: true,
        folder: None,
    })
}

fn display_metadata(layout: &mut Layout, blocks: &HashMap<String, Block>, focus: Option<&Focus>) {
    for tab in layout.spaces.iter_mut().flat_map(|space| &mut space.tabs) {
        for pane in &mut tab.panes {
            if let Some(block) = blocks.get(&pane.id) {
                if let Some(value) = block.title.as_ref().filter(|s| !s.trim().is_empty()) {
                    pane.title.clone_from(value);
                }
                pane.status = block.status();
                pane.agent = block.agent().map(str::to_owned);
                pane.cwd = block.cwd().map(str::to_owned);
            }
        }
        // Rex generates a label from the last eight characters of the window UUID.
        if tab.title.trim().is_empty()
            || tab
                .title
                .strip_prefix("Window ")
                .is_some_and(|suffix| suffix.len() == 8 && tab.id.ends_with(suffix))
        {
            let selected = focus.and_then(|f| tab.panes.iter().find(|p| p.id == f.pane));
            let pane = selected.unwrap_or(&tab.panes[0]);
            tab.title.clone_from(&pane.title);
        }
    }
}

fn shell_quote(value: &str) -> String {
    format!("'{}'", value.replace('\'', "'\\''"))
}

async fn dial(
    connection: &Connection,
    socket_path: &str,
) -> Result<russh::ChannelStream<russh::client::Msg>> {
    let channel = connection.0.channel_open_session().await?;
    let socket = if socket_path.is_empty() {
        String::new()
    } else {
        format!(" -S {}", shell_quote(socket_path))
    };
    channel
        .exec(
            false,
            format!("env PATH=\"$PATH:$HOME/.local/bin:/usr/local/bin\" rex{socket} __internal dial-stdio"),
        )
        .await?;
    Ok(channel.into_stream())
}

pub(in crate::ssh) async fn open(
    connection: Arc<Connection>,
    size: PtySize,
    saved: &str,
    socket_path: &str,
) -> Result<Core> {
    if !socket_path.is_empty() && !socket_path.starts_with('/') {
        return Err(Failure::Rex);
    }
    let socket_path = socket_path.to_owned();
    let (commands, rx) = mpsc::channel(64);
    let (tx, output) = mpsc::channel(8);
    let mut viewer = timeout(DEADLINE, async {
        Viewer::new(dial(&connection, &socket_path).await?, size, saved).await
    })
    .await
    .map_err(|_| Failure::Timeout)??;
    let task = tokio::spawn(async move {
        let _ = viewer.run(|| dial(&connection, &socket_path), rx, tx).await;
    });
    Ok(Core {
        commands,
        output: Mutex::new(output),
        task,
    })
}

struct Viewer<S> {
    control: Control<S>,
    layout: Layout,
    focus: Option<Focus>,
    recent: Vec<Focus>,
    size: PtySize,
    channel: u32,
}

async fn send(tx: &mpsc::Sender<Vec<u8>>, bytes: Vec<u8>) -> Result<()> {
    tx.send(bytes).await.map_err(|_| Failure::Transport)
}

async fn output(tx: &mpsc::Sender<Vec<u8>>, bytes: &[u8]) -> Result<()> {
    if !bytes.is_empty() {
        let mut packet = vec![1];
        packet.extend_from_slice(bytes);
        send(tx, packet).await?;
    }
    Ok(())
}

// Rex interleaves APC records with PTY bytes. Only the data connection's
// own nonce distinguishes them from escape sequences written by a program.
struct Records {
    prefix: Vec<u8>,
    pending: Vec<u8>,
}

impl Records {
    fn new(nonce: u64) -> Self {
        Self {
            prefix: format!("\x1b_rex1;{nonce};").into_bytes(),
            pending: Vec::new(),
        }
    }

    async fn forward(&mut self, tx: &mpsc::Sender<Vec<u8>>, bytes: &[u8]) -> Result<()> {
        let mut pending = std::mem::take(&mut self.pending);
        let mut data = if pending.is_empty() {
            bytes
        } else {
            pending.extend_from_slice(bytes);
            &pending
        };
        let mut pos = 0;
        while let Some(offset) = data[pos..].iter().position(|&b| b == 0x1b) {
            pos += offset;
            let candidate = &data[pos..];
            if self.prefix.starts_with(candidate) {
                self.pending.extend_from_slice(candidate);
                return output(tx, &data[..pos]).await;
            }
            let Some(body) = candidate.strip_prefix(self.prefix.as_slice()) else {
                pos += 1;
                continue;
            };
            let end = body.windows(2).take(4096).position(|w| w == b"\x1b\\");
            let Some(end) = end else {
                if body.len() <= 4096 {
                    self.pending.extend_from_slice(candidate);
                    return output(tx, &data[..pos]).await;
                }
                return Err(Failure::Rex);
            };
            output(tx, &data[..pos]).await?;
            let record: Value = serde_json::from_slice(&body[..end]).map_err(|_| Failure::Rex)?;
            if record["type"] == "resize" {
                let cols = record["cols"].as_u64().ok_or(Failure::Rex)?;
                let rows = record["rows"].as_u64().ok_or(Failure::Rex)?;
                if !(1..=1024).contains(&cols) || !(1..=512).contains(&rows) {
                    return Err(Failure::Rex);
                }
                let mut packet = vec![4];
                packet.extend_from_slice(&(cols as u16).to_le_bytes());
                packet.extend_from_slice(&(rows as u16).to_le_bytes());
                send(tx, packet).await?;
            }
            data = &body[end + 2..];
            pos = 0;
        }
        output(tx, data).await
    }
}

impl<S: AsyncRead + AsyncWrite + Unpin> Viewer<S> {
    async fn new(io: S, size: PtySize, saved: &str) -> Result<Self> {
        let mut ws = connect(io, "control", "rex.control.v1").await?;
        let hello = json!({"type":"hello","api_revision":24,"api_min_revision":0,"client":{"kind":"app","platform":"other","name":"ChouTerm","version":"1"}});
        ws.send(Message::text(hello.to_string()))
            .await
            .map_err(|_| Failure::Rex)?;
        let mut control = Control {
            ws,
            id: 0,
            dirty: false,
            metadata: Metadata::default(),
        };
        if control.receive().await?["type"] != "welcome" {
            return Err(Failure::Rex);
        }
        control
            .call("session.attach_all", json!({"event_scope":"all"}))
            .await?;
        let mut layout = control.layout().await?;
        let initial = saved
            .strip_prefix("fresh:")
            .or_else(|| saved.strip_prefix("startup:"));
        let target = serde_json::from_str::<Focus>(initial.unwrap_or(saved)).unwrap_or_default();
        let focus = if layout.switch(&target) {
            Some(target)
        } else {
            layout.space = layout
                .spaces
                .iter()
                .find(|s| !s.tabs.is_empty())
                .map(|s| s.id.clone())
                .unwrap_or_default();
            initial.and_then(|_| layout.resolve(&target, true))
        };
        Ok(Self {
            control,
            layout,
            focus,
            recent: Vec::new(),
            size,
            channel: 0,
        })
    }

    fn channel(&self) -> u32 {
        if self.focus.is_some() {
            self.channel
        } else {
            0
        }
    }

    async fn publish(&mut self, tx: &mpsc::Sender<Vec<u8>>, notice: Option<&str>) -> Result<()> {
        let mut packet = vec![0];
        let mut layout = self.layout.clone();
        display_metadata(
            &mut layout,
            &self.control.metadata.blocks,
            self.focus.as_ref(),
        );
        let root = json!({
            "alerts":self.control.metadata.drain(), "layout":layout, "focus":self.focus,
            "idle":[], "channel":self.channel(), "canCreateWorkspace":true,
            "notice":notice
        });
        serde_json::to_writer(&mut packet, &root).map_err(|_| Failure::Rex)?;
        send(tx, packet).await
    }

    fn switch(&mut self, target: Focus) -> Result<()> {
        if !self.layout.switch(&target) {
            return Err(Failure::Rex);
        }
        if let Some(previous) = self.focus.replace(target) {
            self.recent.retain(|f| f != &previous);
            self.recent.push(previous);
        }
        Ok(())
    }

    async fn refresh(&mut self) -> Result<()> {
        let next = self.control.layout().await?;
        self.update_layout(next);
        Ok(())
    }

    fn update_layout(&mut self, mut next: Layout) {
        next.space.clone_from(&self.layout.space);
        next.version = self.layout.version;
        if next != self.layout {
            next.version += 1;
            self.recent.retain(|f| next.contains(f));
        }
        if let Some(closed) = &self.focus
            && !next.contains(closed)
        {
            let mut target = self.layout.after_exit(closed, &next);
            if let Some(neighbor) = &target
                && neighbor.tab != closed.tab
                && let Some(last) = self
                    .recent
                    .iter()
                    .rev()
                    .find(|f| f.space == neighbor.space && f.tab == neighbor.tab)
            {
                target = Some(last.clone());
            }
            self.focus = target
                .or_else(|| next.resolve(closed, true))
                .or_else(|| next.resume_if_empty(&self.layout, self.recent.last()));
        }
        if !next
            .spaces
            .iter()
            .any(|s| s.id == next.space && !s.tabs.is_empty())
        {
            next.space = next
                .spaces
                .iter()
                .find(|s| !s.tabs.is_empty())
                .map(|s| s.id.clone())
                .unwrap_or_default();
        }
        self.layout = next;
    }

    async fn select(&mut self, selection: Selection) -> Result<()> {
        let (channel, version) = match &selection {
            Selection::Focus {
                channel, version, ..
            }
            | Selection::Action {
                channel, version, ..
            }
            | Selection::Close {
                channel, version, ..
            }
            | Selection::Move {
                channel, version, ..
            }
            | Selection::Rename {
                channel, version, ..
            }
            | Selection::Transfer {
                channel, version, ..
            } => (*channel, *version),
            // Rex has no way to type into a pane other than the attached one.
            Selection::Deliver { .. } => return Err(Failure::Rex),
        };
        if channel != self.channel() || version != self.layout.version {
            return Err(Failure::Rex);
        }
        let sid = self.layout.space.clone();
        match selection {
            Selection::Focus { target, .. } => return self.switch(target),
            Selection::Action {
                action, name, cwd, ..
            } => {
                let mut shell = json!({"block":{"flavor":"com.superlogical.terminal.shell"}});
                if let Some(path) = cwd {
                    shell["block"]["options"] = json!({"cwd":path});
                }
                let (space, window) = match action.as_str() {
                    "new_workspace" => {
                        let v = self.control.call("session.create", json!({
                            "label":name.unwrap_or_default(),"initial_windows":[{"layout":shell}]
                        })).await?;
                        (
                            v["session_id"].as_str().ok_or(Failure::Rex)?.to_owned(),
                            v["initial_windows"][0].clone(),
                        )
                    }
                    "new_tab" if self.focus.is_some() => (
                        sid.clone(),
                        self.control
                            .call(
                                "session.new_window",
                                json!({"session_id":sid,"layout":shell,"focus":false}),
                            )
                            .await?,
                    ),
                    _ => return Err(Failure::Rex),
                };
                let tab = window["window_id"].as_str().ok_or(Failure::Rex)?.to_owned();
                // Rex appends new windows. Move before the source's right neighbor, if any.
                if action == "new_tab"
                    && let Some(source) = &self.focus
                    && let Some(space) = self.layout.current()
                    && let Some(pair) = space.tabs.windows(2).find(|pair| pair[0].id == source.tab)
                {
                    match self
                        .control
                        .move_window(&sid, &tab, Some(&pair[1].id))
                        .await
                    {
                        // The neighbor may have closed. Still attach the new shell.
                        Ok(()) | Err(Failure::Rex) => {}
                        Err(error) => return Err(error),
                    }
                }
                self.refresh().await?;
                let pane = window["block_ids"][0]
                    .as_str()
                    .ok_or(Failure::Rex)?
                    .to_owned();
                let target = Focus {
                    space,
                    tab,
                    terminal: pane.clone(),
                    pane,
                    created: 0,
                };
                return self.switch(target);
            }
            Selection::Rename {
                space, tab, name, ..
            } => {
                if let Some(tab) = tab {
                    self.control
                        .call(
                            "session.set_window_label",
                            json!({"session_id":space,"window_id":tab,"label":name}),
                        )
                        .await?;
                } else {
                    self.control
                        .call(
                            "session.set_label",
                            json!({"session_id":space,"label":name}),
                        )
                        .await?;
                }
            }
            Selection::Transfer {
                source,
                destination,
                ..
            } => {
                if channel == 0
                    || source.space != sid
                    || destination == sid
                    || !self.layout.contains(&source)
                    || !self
                        .layout
                        .spaces
                        .iter()
                        .any(|space| space.id == destination)
                {
                    return Err(Failure::Rex);
                }
                self.control
                    .call(
                        "session.transfer_window",
                        json!({
                            "session_id":sid, "window_id":source.tab,
                            "to_session_id":destination, "focus":false
                        }),
                    )
                    .await?;
                // Rex closes the old stream. Follow the same block through the
                // destination session so run() attaches it with a fresh channel.
                let moved = self.focus.clone().filter(|f| f.tab == source.tab);
                self.refresh().await?;
                if let Some(mut target) = moved {
                    target.space = destination;
                    if !self.layout.switch(&target) {
                        return Err(Failure::Rex);
                    }
                    self.focus = Some(target);
                }
                return Ok(());
            }
            Selection::Move { from, to, .. } => {
                let tabs = &self.layout.current().ok_or(Failure::Rex)?.tabs;
                let index = |id: &str| tabs.iter().position(|t| t.id == id).ok_or(Failure::Rex);
                let dest = index(&to)?;
                let before = tabs
                    .get(dest + usize::from(index(&from)? < dest))
                    .map(|t| t.id.as_str());
                self.control.move_window(&sid, &from, before).await?;
            }
            Selection::Close { close, .. } => {
                let first = close.first().ok_or(Failure::Rex)?;
                if first.space != sid
                    || !close
                        .iter()
                        .all(|f| f.tab == first.tab && self.layout.contains(f))
                {
                    return Err(Failure::Rex);
                }
                // Close only confirmed block IDs. Another client may have added a split.
                for f in close {
                    self.control
                        .call("block.close", json!({"session_id":sid,"block_id":f.pane}))
                        .await?;
                }
            }
            _ => return Err(Failure::Rex),
        }
        self.refresh().await
    }

    async fn run<F: Future<Output = Result<S>>>(
        &mut self,
        dial: impl Fn() -> F,
        mut rx: mpsc::Receiver<Input>,
        tx: mpsc::Sender<Vec<u8>>,
    ) -> Result<()> {
        let mut stream = None;
        let mut attached: Option<Focus> = None;
        let mut publish = true;
        let mut notice = None;
        loop {
            if self.control.dirty {
                self.refresh().await?;
                publish = true;
            }
            if attached != self.focus {
                stream = None;
                if let Some(old) = attached.take()
                    && self.layout.contains(&old)
                {
                    self.control
                        .call(
                            "session.disown_block",
                            json!({"session_id":old.space,"block_ids":[old.pane]}),
                        )
                        .await?;
                }
                if let Some(f) = &self.focus {
                    let (ws, mut records, snapshot, tail) = timeout(DEADLINE, async {
                        self.control.attach(f, self.size, dial().await?).await
                    })
                    .await
                    .map_err(|_| Failure::Timeout)??;
                    self.channel = self.channel.checked_add(1).ok_or(Failure::Rex)?;
                    attached = Some(f.clone());
                    self.publish(&tx, None).await?;
                    send(&tx, snapshot).await?;
                    records.forward(&tx, &tail).await?;
                    stream = Some((ws, records));
                    publish = false;
                }
            }
            if publish || self.control.metadata.changed {
                self.publish(&tx, notice.take()).await?;
                publish = false
            }
            tokio::select! {
                // A second workspace change can arrive while a refresh is reading
                // the first one. Don't wait for unrelated traffic to publish it.
                _ = std::future::ready(()), if self.control.dirty => {}
                event = self.control.receive() => { event?; }
                data = async { message(&mut stream.as_mut().unwrap().0).await }, if stream.is_some() => {
                    match data {
                        Ok(msg) => stream.as_mut().unwrap().1.forward(&tx, &msg.into_data()).await?,
                        Err(_) => {
                            self.refresh().await?;
                            if attached == self.focus {
                                return Err(Failure::Transport);
                            }
                            publish = true;
                        }
                    }
                }
                input = rx.recv() => match input {
                    None => return Ok(()),
                    Some(Input::Resize(size)) => {
                        self.size = size;
                        if let Some(f) = &self.focus {
                            self.control.resize(f, size).await?;
                        }
                    }
                    Some(Input::Select(selection)) => {
                        match self.select(selection).await {
                            Err(Failure::Rex) => notice = Some("Rex could not apply that change"),
                            result => result?,
                        }
                        publish = true;
                    }
                    Some(Input::Data(channel, bytes)) => {
                        if let Some(f) = &self.focus && channel == self.channel
                            && let Ok(text) = std::str::from_utf8(&bytes) {
                            self.control.write(f, text).await?;
                        }
                    }
                    Some(Input::Insert(channel, bytes, done)) => {
                        if let Some(f) = &self.focus && channel == self.channel && !done.is_closed()
                            && let Ok(text) = std::str::from_utf8(&bytes) {
                            self.control.write(f, text).await?;
                            let _ = done.send(());
                        }
                    }
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn closing_tabs_prefers_left_then_right_then_the_last_workspace() {
        use tokio_tungstenite::tungstenite::protocol::Role;

        let session = |id: &str, tabs: &[&str]| {
            let windows: Vec<_> = tabs
                .iter()
                .map(|tab| {
                    json!({"window_id":tab,"layers":[{"blocks":[
                        {"creator_name":TERMINAL,"block_id":tab}
                    ]}]})
                })
                .collect();
            space(&json!({"session_id":id,"windows":windows})).unwrap()
        };
        let layout = |tabs: &[&str]| Layout {
            spaces: vec![session("other", &["x", "y"]), session("work", tabs)],
            ..Default::default()
        };
        let mut viewer = Viewer {
            control: Control {
                ws: Socket::from_raw_socket(tokio::io::empty(), Role::Client, None).await,
                dirty: false,
                metadata: Metadata::default(),
                id: 0,
            },
            layout: Layout::default(),
            focus: None,
            recent: Vec::new(),
            size: PtySize {
                cols: 80,
                rows: 24,
                width: 640,
                height: 384,
            },
            channel: 0,
        };
        viewer.update_layout(layout(&["a", "b", "c", "d", "e"]));
        assert!(viewer.focus.is_none());
        for (space, tab) in [("other", "y"), ("work", "a"), ("work", "c")] {
            viewer
                .switch(Focus {
                    space: space.into(),
                    tab: tab.into(),
                    pane: tab.into(),
                    terminal: tab.into(),
                    created: 0,
                })
                .unwrap();
        }
        viewer.update_layout(layout(&["a", "b", "c", "d"]));
        assert_eq!(viewer.focus.as_ref().unwrap().tab, "c");
        viewer.update_layout(layout(&["a", "b", "d"]));
        assert_eq!(viewer.focus.as_ref().unwrap().tab, "b");
        viewer.update_layout(layout(&["a", "d"]));
        assert_eq!(viewer.focus.as_ref().unwrap().tab, "a");
        viewer.update_layout(layout(&["d"]));
        assert_eq!(viewer.focus.as_ref().unwrap().tab, "d");
        viewer.update_layout(layout(&[]));
        assert_eq!(viewer.layout.space, "other");
        assert_eq!(viewer.focus.as_ref().unwrap().tab, "y");
        viewer.update_layout(Layout::default());
        assert!(viewer.focus.is_none());
    }

    #[test]
    fn empty_sessions_have_no_tabs() {
        for view in [
            json!({"session_id":"s"}),
            json!({"session_id":"s","windows":null}),
            json!({"session_id":"s","windows":[]}),
        ] {
            assert!(space(&view).unwrap().tabs.is_empty());
        }
        assert!(space(&json!({"session_id":"s","windows":false})).is_err());
    }

    #[test]
    fn automatic_tabs_follow_the_selected_terminal_but_renamed_tabs_keep_their_label() {
        let view = json!({"session_id":"s","windows":[
            {"window_id":"window:1234-5678abcdef01","label":"Window abcdef01","layers":[{"blocks":[
                {"creator_name":TERMINAL,"block_id":"a","label":"shell"},
                {"creator_name":TERMINAL,"block_id":"b","label":"shell"}
            ]}]},
            {"window_id":"window:1234-5678abcdef02","label":"Build","layers":[{"blocks":[
                {"creator_name":TERMINAL,"block_id":"c","label":"shell"}
            ]}]}
        ]});
        let mut layout = Layout {
            spaces: vec![space(&view).unwrap()],
            ..Default::default()
        };
        let focus = Focus {
            pane: "b".into(),
            ..Default::default()
        };
        let mut blocks = HashMap::new();
        for (id, name) in [("b", "Editor"), ("c", "Tests")] {
            let mut block = Block::default();
            block.seed("title", &json!({"title":name}));
            blocks.insert(id.to_owned(), block);
        }
        display_metadata(&mut layout, &blocks, Some(&focus));
        let tabs = &layout.spaces[0].tabs;
        assert_eq!(tabs[0].title, "Editor");
        assert_eq!(tabs[0].panes[0].title, "shell");
        assert_eq!(tabs[1].title, "Build");
        assert_eq!(tabs[1].panes[0].title, "Tests");
    }

    #[tokio::test]
    async fn resize_records_preserve_output_order_across_frame_boundaries() {
        let bytes = b"\x1b[2Jbefore\x1b_rex1;42;{\"type\":\"resize\",\"cols\":300,\"rows\":40}\x1b\\after\x1b_rex1;7;{}\x1b\\";
        for split in 0..=bytes.len() {
            let mut records = Records::new(42);
            let (tx, mut rx) = mpsc::channel(8);
            records.forward(&tx, &bytes[..split]).await.unwrap();
            records.forward(&tx, &bytes[split..]).await.unwrap();
            let mut output = Vec::new();
            while let Ok(packet) = rx.try_recv() {
                match packet[0] {
                    1 => output.extend_from_slice(&packet[1..]),
                    4 => {
                        assert_eq!(packet, [4, 44, 1, 40, 0]);
                        assert_eq!(output, b"\x1b[2Jbefore");
                        output.clear();
                    }
                    _ => panic!("unexpected packet"),
                }
            }
            assert_eq!(output, b"after\x1b_rex1;7;{}\x1b\\");
        }
    }

    #[test]
    fn fragmented_snapshot_preserves_following_output() {
        let bytes = b"GHOSTSNP\x01\0\x01\0\x02\0\0\0\0\0\0\0ab\x06\0\0\0\0\0\0\0\0\0prompt";
        let mut pos = 10;
        for i in 0..32 {
            assert_eq!(snapshot_end(&bytes[..i], &mut pos), Ok(None))
        }
        assert_eq!(snapshot_end(bytes, &mut pos), Ok(Some(32)));
        assert_eq!(&bytes[pos..], b"prompt");
    }

    #[tokio::test]
    #[ignore = "requires CHOUTERM_REX_TEST_SOCKET pointing at an isolated Rex server with a cat block"]
    async fn live_terminal() {
        use tokio::net::UnixStream;
        let path = std::env::var("CHOUTERM_REX_TEST_SOCKET").unwrap();
        let size = PtySize {
            cols: 80,
            rows: 24,
            width: 640,
            height: 384,
        };
        let dial = || async {
            UnixStream::connect(&path)
                .await
                .map_err(|_| Failure::Transport)
        };
        let mut viewer = Viewer::new(dial().await.unwrap(), size, "fresh:")
            .await
            .unwrap();
        let original = viewer.focus.clone().unwrap();
        let process = viewer
            .control
            .call(
                "com.superlogical.terminal.process",
                json!({
                    "session_id":original.space, "block_id":original.pane, "args":{}
                }),
            )
            .await
            .unwrap();
        assert_eq!(
            process["foreground"]["name"], "cat",
            "use an isolated cat block"
        );
        let directory = process["foreground"]["cwd"].as_str().unwrap();
        let mut missing = original.clone();
        missing.terminal = "missing".into();
        let saved = serde_json::to_string(&missing).unwrap();
        let mut resumed = Viewer::new(dial().await.unwrap(), size, &saved)
            .await
            .unwrap();
        assert!(resumed.focus.is_none());
        resumed
            .select(Selection::Action {
                action: "new_workspace".into(),
                channel: 0,
                version: resumed.layout.version,
                nonce: "project".into(),
                name: Some("project".into()),
                cwd: Some("/tmp".into()),
            })
            .await
            .unwrap();
        let project = resumed.focus.clone().unwrap();
        let process = resumed
            .control
            .call(
                "com.superlogical.terminal.process",
                json!({"session_id":project.space, "block_id":project.pane, "args":{}}),
            )
            .await
            .unwrap();
        assert_eq!(process["foreground"]["cwd"], "/tmp");
        resumed
            .control
            .call("session.destroy", json!({"session_id":project.space}))
            .await
            .unwrap();
        let new_tab = |version| Selection::Action {
            action: "new_tab".into(),
            channel: 0,
            version,
            nonce: String::new(),
            name: None,
            cwd: Some(directory.into()),
        };
        viewer.select(new_tab(viewer.layout.version)).await.unwrap();
        let new = viewer.focus.clone().unwrap();
        assert_ne!(new.tab, original.tab);
        viewer.select(new_tab(viewer.layout.version)).await.unwrap();
        let right = viewer.focus.clone().unwrap();
        viewer.switch(new.clone()).unwrap();
        viewer.select(new_tab(viewer.layout.version)).await.unwrap();
        let inserted = viewer.focus.clone().unwrap();
        let tabs = &viewer.layout.current().unwrap().tabs;
        assert_eq!(
            tabs.iter().map(|t| &t.id).collect::<Vec<_>>(),
            [&original.tab, &new.tab, &inserted.tab, &right.tab]
        );
        assert_eq!(
            viewer.control.metadata.blocks[&inserted.pane].cwd(),
            Some(directory)
        );
        for tab in [inserted, right, new] {
            viewer
                .select(Selection::Close {
                    close: vec![tab],
                    channel: 0,
                    version: viewer.layout.version,
                })
                .await
                .unwrap();
        }
        assert_eq!(viewer.focus.as_ref(), Some(&original));
        let (tx, mut output) = mpsc::channel::<Vec<u8>>(8);
        let (commands, rx) = mpsc::channel(8);
        let test = async {
            let packet = output.recv().await.unwrap();
            let layout: Value = serde_json::from_slice(&packet[1..]).unwrap();
            assert_eq!(layout["channel"], 1);
            let current = layout["layout"]["spaces"]
                .as_array()
                .unwrap()
                .iter()
                .find(|space| space["id"] == original.space)
                .unwrap();
            assert!(
                current["tabs"][0]["panes"][0]["cwd"]
                    .as_str()
                    .unwrap()
                    .starts_with('/')
            );
            let snapshot = output.recv().await.unwrap();
            let mut term = crate::terminal::Terminal::from_snapshot(&snapshot[1..]).unwrap();
            assert_eq!(&term.frame(true).unwrap()[..2], &[80, 24]);
            let (done, ack) = tokio::sync::oneshot::channel();
            commands
                .send(Input::Insert(2, b"stale".to_vec(), done))
                .await
                .unwrap();
            assert!(ack.await.is_err());
            let (done, ack) = tokio::sync::oneshot::channel();
            drop(ack);
            commands
                .send(Input::Insert(1, b"stale".to_vec(), done))
                .await
                .unwrap();
            let (done, ack) = tokio::sync::oneshot::channel();
            commands
                .send(Input::Insert(1, vec![0x80], done))
                .await
                .unwrap();
            assert!(ack.await.is_err());
            commands
                .send(Input::Data(1, b"\x1b[M \x80!".to_vec()))
                .await
                .unwrap();
            commands
                .send(Input::Data(2, b"stale\r".to_vec()))
                .await
                .unwrap();
            commands
                .send(Input::Data(1, b"hello\r".to_vec()))
                .await
                .unwrap();
            let mut received = Vec::new();
            while !received.windows(5).any(|s| s == b"hello") {
                let packet = output.recv().await.unwrap();
                if packet[0] == 1 {
                    received.extend_from_slice(&packet[1..])
                }
            }
            assert!(!received.windows(5).any(|s| s == b"stale"));
            let mut other = Viewer::new(dial().await.unwrap(), size, "fresh:")
                .await
                .unwrap();
            let wider = PtySize {
                cols: 120,
                width: 960,
                ..size
            };
            let _stream = other
                .control
                .attach(&original, wider, dial().await.unwrap())
                .await
                .unwrap();
            loop {
                let packet = output.recv().await.unwrap();
                if packet[0] == 4 {
                    assert_eq!(packet, [4, 120, 0, 24, 0]);
                    break;
                }
            }
            // cat echoes the OSC sequence to the PTY, triggering a Rex title event.
            let title = format!("test-{}", rand::random::<u32>());
            other
                .control
                .write(&original, &format!("\x1b]2;{title}\x07\r"))
                .await
                .unwrap();
            loop {
                let packet = output.recv().await.unwrap();
                if packet[0] == 0 {
                    let packet: Value = serde_json::from_slice(&packet[1..]).unwrap();
                    if packet["layout"]["spaces"]
                        .as_array()
                        .unwrap()
                        .iter()
                        .any(|space| space["tabs"][0]["title"] == title)
                    {
                        break;
                    }
                }
            }
            // This viewer has no data stream and only sees server-wide events.
            while resumed.control.metadata.blocks[&original.pane]
                .title
                .as_ref()
                != Some(&title)
            {
                resumed.control.receive().await.unwrap();
            }
            let reports = concat!(
                "\x1b]7501;app=codex:state=working\x1b\\\r",
                "\x1b]7501;app=codex:state=blocked:kind=permission\x1b\\\r",
                "\x1b]777;notify;Build;Ready\x07\r"
            );
            other.control.write(&original, reports).await.unwrap();
            let mut kinds = Vec::new();
            while kinds.len() < 2 {
                let packet = output.recv().await.unwrap();
                if packet[0] == 0 {
                    let packet: Value = serde_json::from_slice(&packet[1..]).unwrap();
                    for alert in packet["alerts"].as_array().unwrap() {
                        assert_eq!(alert["terminal"], original.pane);
                        kinds.push(alert["kind"].as_str().unwrap().to_owned());
                    }
                }
            }
            assert_eq!(kinds, ["blocked", "terminal"]);
            let mut hidden = Vec::new();
            while hidden.len() < 2 {
                resumed.control.receive().await.unwrap();
                hidden.extend(resumed.control.metadata.drain().into_iter().map(|a| a.kind));
            }
            assert_eq!(hidden, kinds);
            let mut reconnected = Viewer::new(dial().await.unwrap(), size, "fresh:")
                .await
                .unwrap();
            assert_eq!(
                reconnected.control.metadata.blocks[&original.pane].title,
                Some(title)
            );
            assert!(reconnected.control.metadata.drain().is_empty());
            assert_eq!(
                reconnected.control.metadata.blocks[&original.pane].agent(),
                Some("codex")
            );
            assert_eq!(
                reconnected.control.metadata.blocks[&original.pane].status(),
                herdr_protocol::control::HerdrAgentStatus::Blocked
            );
            reconnected
                .select(new_tab(reconnected.layout.version))
                .await
                .unwrap();
            let background = reconnected.focus.clone().unwrap();
            let empty = reconnected
                .control
                .call("session.create", json!({}))
                .await
                .unwrap();
            let destination = empty["session_id"].as_str().unwrap();
            transfer_round_trip(&commands, &mut output, &original, background, destination).await;
            reconnected
                .control
                .call("session.destroy", json!({"session_id":destination}))
                .await
                .unwrap();
        };
        tokio::select! {
            r=viewer.run(dial,rx,tx)=>panic!("Rex stopped: {r:?}"),
            result=timeout(DEADLINE,test)=>result.unwrap(),
        }
    }

    async fn transfer_round_trip(
        commands: &mpsc::Sender<Input>,
        output: &mut mpsc::Receiver<Vec<u8>>,
        original: &Focus,
        background: Focus,
        destination: &str,
    ) {
        async fn next_layout(output: &mut mpsc::Receiver<Vec<u8>>) -> Value {
            loop {
                let packet = output.recv().await.unwrap();
                if packet[0] == 0 {
                    let layout: Value = serde_json::from_slice(&packet[1..]).unwrap();
                    assert!(layout["notice"].is_null());
                    return layout;
                }
            }
        }

        let transfer = |layout: &Value, source: Focus, space: &str| {
            Input::Select(Selection::Transfer {
                source,
                destination: space.to_owned(),
                channel: layout["channel"].as_u64().unwrap() as u32,
                version: layout["layout"]["version"].as_u64().unwrap(),
            })
        };
        let mut layout = next_layout(output).await;
        let has_destination = |packet: &Value| {
            packet["layout"]["spaces"]
                .as_array()
                .unwrap()
                .iter()
                .any(|space| space["id"] == destination)
        };
        while !has_destination(&layout) {
            layout = next_layout(output).await;
        }
        let channel = layout["channel"].as_u64().unwrap();
        commands
            .send(transfer(&layout, background.clone(), destination))
            .await
            .unwrap();
        loop {
            layout = next_layout(output).await;
            assert_eq!(layout["channel"], channel);
            assert_eq!(layout["focus"]["terminal"], original.terminal);
            if layout["layout"]["spaces"]
                .as_array()
                .unwrap()
                .iter()
                .any(|s| s["id"] == destination && s["tabs"][0]["id"] == background.tab)
            {
                break;
            }
        }
        for space in [destination, original.space.as_str()] {
            let channel = layout["channel"].as_u64().unwrap() as u32;
            let source = serde_json::from_value(layout["focus"].clone()).unwrap();
            commands
                .send(transfer(&layout, source, space))
                .await
                .unwrap();
            let (done, ack) = tokio::sync::oneshot::channel();
            commands
                .send(Input::Insert(channel, b"stale".to_vec(), done))
                .await
                .unwrap();
            while layout["channel"] == channel {
                layout = next_layout(output).await;
            }
            assert_eq!(layout["focus"]["space"], space);
            assert_eq!(layout["focus"]["terminal"], original.terminal);
            assert_eq!(layout["channel"], channel + 1);
            let snapshot = output.recv().await.unwrap();
            assert_eq!(snapshot[0], 3);
            assert!(ack.await.is_err());
            commands
                .send(Input::Data(channel + 1, b"moved\r".to_vec()))
                .await
                .unwrap();
            let mut received = Vec::new();
            while !received.windows(5).any(|s| s == b"moved") {
                let packet = output.recv().await.unwrap();
                if packet[0] == 1 {
                    received.extend_from_slice(&packet[1..]);
                }
            }
            assert!(!received.windows(5).any(|s| s == b"stale"));
        }
    }
}
