mod layout;
pub(super) mod rex;
use super::{Channel, ChannelMsg, Connection, Duration, Failure, Msg, PtySize, timeout};
use crate::terminal::{
    MAX_NOTIFICATION_BODY, MAX_NOTIFICATION_TITLE, sanitize_notification_text,
};
use herdr_protocol::hc::{
    documents::{APP_DOCUMENT, Document, Documents},
    endpoint,
    events::{Decoder, Notification, Snapshot, reported_status},
    generated::{
        DocGetParams, Request, Response, TerminalGetParams, TerminalKillParams,
        TerminalSendParams,
    },
    session::{Action, Session, StreamItem},
    terminal::Geometry,
    wire::Kind,
};
use layout::{Focus, Layout, document_key};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::collections::{HashMap, HashSet, VecDeque};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    sync::{Mutex, mpsc},
    task::JoinHandle,
    time::Instant,
};

const DEADLINE: Duration = Duration::from_secs(12);
// terminal.send waits for the target to go quiet before typing.
const DELIVERY_DEADLINE: Duration = Duration::from_secs(20);
const MAX_DELIVERY_BYTES: usize = 256 * 1024;
const MAX_DELIVERIES: usize = 8;
type Result<T> = std::result::Result<T, Failure>;
impl From<herdr_protocol::hc::Error> for Failure {
    fn from(_: herdr_protocol::hc::Error) -> Self {
        Self::Core
    }
}

fn geometry(size: PtySize) -> Result<Geometry> {
    Ok(Geometry::new(
        size.cols,
        size.rows,
        [
            size.width.checked_div(size.cols).unwrap_or(0),
            size.height.checked_div(size.rows).unwrap_or(0),
        ],
    )?)
}

pub(super) async fn probe(
    connection: &Connection,
    command: String,
    limit: usize,
) -> Result<Vec<u8>> {
    let mut channel = connection.0.channel_open_session().await?;
    let bytes = read_probe(&mut channel, command.into_bytes(), limit + 1).await?;
    if bytes.len() > limit {
        return Err(Failure::Core);
    }
    Ok(bytes)
}

pub(super) async fn read_probe(
    channel: &mut Channel<Msg>,
    command: Vec<u8>,
    limit: usize,
) -> Result<Vec<u8>> {
    channel.exec(false, command).await?;
    let mut output = Vec::new();
    while let Some(msg) = channel.wait().await {
        match msg {
            ChannelMsg::Data { data } => {
                output.extend_from_slice(&data[..data.len().min(limit - output.len())]);
                if output.len() == limit {
                    break;
                }
            }
            ChannelMsg::Close | ChannelMsg::Eof => break,
            _ => {}
        }
    }
    Ok(output)
}

async fn connect(connection: &Connection) -> Result<Channel<Msg>> {
    let discovery = probe(
        connection,
        endpoint::discover_command("hc", "", None)?,
        65536,
    )
    .await?;
    let info = endpoint::parse_discovery(&discovery)?.ok_or(Failure::Core)?;
    if let Ok(Ok(socket)) = timeout(
        Duration::from_secs(4),
        connection.0.channel_open_direct_streamlocal(info.socket),
    )
    .await
    {
        return Ok(socket);
    }
    if !info.installed {
        return Err(Failure::Core);
    }
    let channel = connection.0.channel_open_session().await?;
    channel
        .exec(
            false,
            endpoint::connect_command(&info.command, &info.session, true)?,
        )
        .await?;
    Ok(channel)
}

pub enum Input {
    Data(u32, Vec<u8>),
    Insert(u32, Vec<u8>, tokio::sync::oneshot::Sender<()>),
    Resize(PtySize),
    Select(Selection),
}

#[derive(Deserialize)]
#[serde(untagged)]
pub enum Selection {
    Focus {
        target: Focus,
        channel: u32,
        version: u64,
    },
    Action {
        action: String,
        channel: u32,
        version: u64,
        nonce: String,
        name: Option<String>,
        cwd: Option<String>,
    },
    Close {
        close: Vec<Focus>,
        version: u64,
        channel: u32,
    },
    Transfer {
        source: Focus,
        destination: String,
        version: u64,
        channel: u32,
    },
    Move {
        channel: u32,
        from: String,
        to: String,
        version: u64,
    },
    Rename {
        space: String,
        tab: Option<String>,
        name: String,
        version: u64,
        channel: u32,
    },
    Deliver {
        deliver: Focus,
        text: String,
        nonce: String,
    },
}

pub struct Core {
    pub commands: mpsc::Sender<Input>,
    pub output: Mutex<mpsc::Receiver<Vec<u8>>>,
    task: JoinHandle<()>,
}
impl Drop for Core {
    fn drop(&mut self) {
        self.task.abort();
    }
}

impl Core {
    pub async fn open(connection: &Connection, size: PtySize, resume: &str) -> Result<Self> {
        let fresh = resume.strip_prefix("fresh:");
        let startup = resume.strip_prefix("startup:");
        let saved = serde_json::from_str::<Focus>(fresh.or(startup).unwrap_or(resume)).ok();
        let hint = if fresh.is_some() {
            let cmd = endpoint::posix_command(
                r#"head -c 262145 "${XDG_CONFIG_HOME:-$HOME/.config}/herdr-app/view.json" 2>/dev/null"#,
            );
            timeout(Duration::from_secs(3), probe(connection, cmd, 262144))
                .await
                .ok()
                .and_then(std::result::Result::ok)
                .and_then(|b| Focus::desktop(&b))
                .or_else(|| saved.clone())
                .or_else(|| Some(Focus::default()))
        } else {
            startup.map(|_| saved.clone().unwrap_or_default())
        };
        let channel = timeout(DEADLINE, connect(connection))
            .await
            .map_err(|_| Failure::Timeout)??;
        let mut link = Link::new(channel.into_stream());
        let initial = hint.is_some();
        let mut viewer = timeout(DEADLINE, Viewer::new(&mut link, size, saved, hint))
            .await
            .map_err(|_| Failure::Timeout)??;
        if initial && viewer.can_start_first() {
            let command = endpoint::posix_command(r#"printf '%s' "$HOME""#);
            let home = timeout(Duration::from_secs(3), probe(connection, command, 4096))
                .await
                .ok()
                .and_then(Result::ok)
                .and_then(|bytes| String::from_utf8(bytes).ok())
                .filter(|s| s.starts_with('/') && !s.chars().any(char::is_control));
            timeout(DEADLINE, viewer.start_first(&mut link, home))
                .await
                .map_err(|_| Failure::Timeout)??;
        }
        let (commands, rx) = mpsc::channel(64);
        let (tx, output) = mpsc::channel(8);
        let task = tokio::spawn(async move {
            let _ = viewer.run(&mut link, rx, tx).await;
        });
        Ok(Self {
            commands,
            output: Mutex::new(output),
            task,
        })
    }
}

type Reply = std::result::Result<Response, herdr_protocol::hc::Error>;

// One task owns the wire session. RPCs are serialized while the protocol
// continues buffering channel frames within their advertised credit limits.
// Background requests are the exception: their replies are parked so a
// slow call never stalls the stream.
struct Link<S> {
    stream: S,
    session: Session,
    background: HashSet<u64>,
    parked: Vec<(u64, Reply)>,
}
impl<S: AsyncRead + AsyncWrite + Unpin> Link<S> {
    fn new(stream: S) -> Self {
        Self {
            stream,
            session: Session::default(),
            background: HashSet::new(),
            parked: Vec::new(),
        }
    }
    async fn write(&mut self, data: &[u8]) -> Result<()> {
        timeout(DEADLINE, self.stream.write_all(data))
            .await
            .map_err(|_| Failure::Timeout)?
            .map_err(|_| Failure::Transport)
    }
    async fn receive(&mut self) -> Result<Option<(u64, Reply)>> {
        let mut bytes = [0; 32768];
        let count = self
            .stream
            .read(&mut bytes)
            .await
            .map_err(|_| Failure::Transport)?;
        if count == 0 {
            return Err(Failure::Transport);
        }
        let mut reply = None;
        for action in self.session.receive(&bytes[..count])? {
            match action {
                Action::Send(frame) => self.write(&frame).await?,
                Action::Reply { id, result } if self.background.remove(&id) => {
                    self.parked.push((id, result));
                }
                Action::Reply { id, result } => reply = Some((id, result)),
                Action::Ready(_) | Action::Channel(_) => {}
            }
        }
        Ok(reply)
    }
    async fn call(&mut self, req: Request) -> Result<Option<Response>> {
        let (id, frame) = self.session.request(req)?;
        self.write(&frame).await?;
        timeout(DEADLINE, async {
            loop {
                if let Some((got, reply)) = self.receive().await? {
                    if got != id {
                        return Err(Failure::Core);
                    }
                    return match reply {
                        Ok(response) => Ok(Some(response)),
                        Err(herdr_protocol::hc::Error::Rpc(_)) => Ok(None),
                        Err(_) => Err(Failure::Core),
                    };
                }
            }
        })
        .await
        .map_err(|_| Failure::Timeout)?
    }
    async fn start(&mut self, req: Request) -> Result<u64> {
        let (id, frame) = self.session.request(req)?;
        self.write(&frame).await?;
        self.background.insert(id);
        Ok(id)
    }
    async fn cancel(&mut self, id: u64) -> Result<()> {
        self.background.remove(&id);
        for frame in self.session.cancel(id)? {
            self.write(&frame).await?;
        }
        Ok(())
    }
    async fn credit(&mut self, id: u32, count: usize) -> Result<()> {
        if let Some(data) = self.session.consumed(id, count)? {
            self.write(&data).await?;
        }
        Ok(())
    }
    async fn detach(&mut self, channel: u32) -> Result<()> {
        if channel != 0
            && let Some(data) = self.session.close_channel(channel)?
        {
            self.write(&data).await?;
        }
        Ok(())
    }
    // A close can arrive alongside an RPC reply before the next drain.
    async fn focus(&mut self, channel: u32, focused: bool) -> Result<bool> {
        match self
            .session
            .channel_frame(channel, Kind::Focus, vec![u8::from(focused)])
        {
            Ok(frame) => {
                self.write(&frame).await?;
                Ok(true)
            }
            Err(herdr_protocol::hc::Error::UnknownChannel(_)) => {
                self.detach(channel).await?;
                Ok(false)
            }
            Err(error) => Err(error.into()),
        }
    }

    async fn frame(&mut self, channel: u32, kind: Kind, bytes: Vec<u8>) -> Result<()> {
        let frame = self.session.channel_frame(channel, kind, bytes)?;
        self.write(&frame).await
    }
}

// Keep recent PTYs at their phone geometry. Reattaching can make a TUI
// reflow and repaint its entire transcript on every tab switch.
const MAX_IDLE: usize = 3;
const MAX_CORE_ALERTS: usize = 16;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum AlertKind {
    Done,
    Blocked,
}

impl AlertKind {
    fn as_str(self) -> &'static str {
        match self {
            Self::Done => "done",
            Self::Blocked => "blocked",
        }
    }

    fn from_terminal(terminal: &herdr_protocol::hc::generated::Terminal) -> Option<Self> {
        if terminal.state != "live" || terminal.address.contains('/') {
            return None;
        }
        match reported_status(terminal).map(|s| s.state.as_str()) {
            Some("done") => Some(Self::Done),
            Some("blocked" | "error") => Some(Self::Blocked),
            _ => None,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
struct CoreAlert {
    terminal: String,
    created: u64,
    kind: &'static str,
    title: String,
    message: String,
}

#[derive(Default)]
struct StatusTracker {
    states: HashMap<(String, u64), Option<AlertKind>>,
    pending: VecDeque<CoreAlert>,
}

impl StatusTracker {
    fn from_snapshot(snapshot: &Snapshot) -> Self {
        let mut tracker = Self::default();
        tracker.reset(snapshot);
        tracker
    }

    fn reset(&mut self, snapshot: &Snapshot) {
        self.states.clear();
        self.pending.clear();
        for t in snapshot.terminals() {
            if t.state == "live" && !t.address.contains('/') {
                self.states
                    .insert((t.address.clone(), t.created_ms), AlertKind::from_terminal(t));
            }
        }
    }

    fn observe(&mut self, notification: &Notification, snapshot: &Snapshot, old_seq: u64) {
        match notification {
            Notification::Missed { seq, .. } if *seq >= old_seq => {
                self.reset(snapshot);
            }
            Notification::Event(ev) if ev.seq > old_seq => {
                let Some(addr) = &ev.terminal else {
                    return;
                };
                match ev.kind.as_str() {
                    "status" => {
                        let Some(t) = snapshot.terminal(addr) else {
                            return;
                        };
                        if t.state != "live" || t.address.contains('/') {
                            self.pending.retain(|a| a.terminal != *addr);
                            return;
                        }
                        let next = AlertKind::from_terminal(t);
                        let prev = self
                            .states
                            .insert((t.address.clone(), t.created_ms), next)
                            .flatten();
                        if next.is_none() {
                            self.pending.retain(|a| a.terminal != *addr);
                        } else if let Some(kind) = next
                            && prev != Some(kind)
                        {
                            self.pending.retain(|a| a.terminal != *addr);
                            let status = reported_status(t);
                            let title = status
                                .and_then(|s| s.title.as_deref())
                                .map(|s| sanitize_notification_text(s, MAX_NOTIFICATION_TITLE))
                                .unwrap_or_default();
                            let message = status
                                .and_then(|s| s.msg.as_deref())
                                .map(|s| sanitize_notification_text(s, MAX_NOTIFICATION_BODY))
                                .unwrap_or_default();
                            if self.pending.len() >= MAX_CORE_ALERTS {
                                self.pending.pop_front();
                            }
                            self.pending.push_back(CoreAlert {
                                terminal: t.address.clone(),
                                created: t.created_ms,
                                kind: kind.as_str(),
                                title,
                                message,
                            });
                        }
                    }
                    "created" | "restarted" => {
                        self.states.retain(|(a, _), _| a != addr);
                        self.pending.retain(|a| a.terminal != *addr);
                        if let Some(t) = snapshot.terminal(addr)
                            && t.state == "live"
                            && !t.address.contains('/')
                        {
                            self.states.insert(
                                (t.address.clone(), t.created_ms),
                                AlertKind::from_terminal(t),
                            );
                        }
                    }
                    "removed" | "finished" | "lost" => {
                        self.states.retain(|(a, _), _| a != addr);
                        self.pending.retain(|a| a.terminal != *addr);
                    }
                    _ => {}
                }
            }
            _ => {}
        }
    }

    fn drain(&mut self) -> Vec<CoreAlert> {
        self.pending.drain(..).collect()
    }

    fn has_pending(&self) -> bool {
        !self.pending.is_empty()
    }
}

struct IdlePane {
    focus: Focus,
    channel: u32,
    size: Geometry,
}

#[derive(Serialize, Debug, PartialEq)]
struct Delivered {
    nonce: String,
    ok: bool,
    reason: &'static str,
}

struct Delivery {
    nonce: String,
    deadline: Instant,
}

fn delivery_reason(reply: Reply) -> &'static str {
    match reply {
        Ok(Response::TerminalSend(_)) => "sent",
        Err(herdr_protocol::hc::Error::Rpc(error)) => {
            match error.data.as_ref().map(|d| d.kind.as_str()) {
                Some("blocked") => "blocked",
                Some("not_found" | "finished" | "unavailable" | "machine_unknown") => {
                    "unavailable"
                }
                _ => "rejected",
            }
        }
        _ => "unknown",
    }
}

struct Viewer {
    deliveries: HashMap<u64, Delivery>,
    delivered: Vec<Delivered>,
    idle: Vec<IdlePane>,
    events: u32,
    decoder: Decoder,
    snapshot: Snapshot,
    alerts: StatusTracker,
    docs: Documents,
    layout: Layout,
    focus: Option<Focus>,
    pending_close: Option<Focus>,
    channel: u32,
    size: Geometry,
    notice: Option<&'static str>,
}

impl Viewer {
    async fn new<S: AsyncRead + AsyncWrite + Unpin>(
        link: &mut Link<S>,
        size: PtySize,
        saved: Option<Focus>,
        desktop: Option<Focus>,
    ) -> Result<Self> {
        link.write(&Session::hello_request()).await?;
        while link.session.hello().is_none() {
            link.receive().await?;
        }
        let Some(Response::EventsSubscribe(sub)) = link
            .call(Request::events_subscribe(Default::default()))
            .await?
        else {
            return Err(Failure::Core);
        };
        let events = sub.channel.ok_or(Failure::Core)?;
        link.session.claim_channel(events)?;
        let snapshot = Snapshot::new(*sub)?;
        let alerts = StatusTracker::from_snapshot(&snapshot);
        let mut viewer = Self {
            deliveries: HashMap::new(),
            delivered: Vec::new(),
            idle: Vec::new(),
            events,
            decoder: Decoder::default(),
            snapshot,
            alerts,
            docs: Documents::default(),
            layout: Layout::default(),
            focus: None,
            pending_close: None,
            channel: 0,
            size: geometry(size)?,
            notice: None,
        };
        viewer.fetch(link).await?;
        let initial = desktop.is_some();
        let hint = desktop.as_ref().or(saved.as_ref()).ok_or(Failure::Core)?;
        viewer.layout = Layout::read(&viewer.snapshot, &viewer.docs, &hint.space, initial)?;
        if initial
            && viewer.layout.space != hint.space
            && let Some(previous) = &saved
        {
            viewer.layout = Layout::read(&viewer.snapshot, &viewer.docs, &previous.space, true)?;
        }
        let target = if initial {
            viewer.layout.initial(hint, saved.as_ref())
        } else {
            viewer.layout.resolve(hint, false)
        };
        if let Some(target) = target {
            viewer.attach(link, target).await?;
        }
        Ok(viewer)
    }

    async fn fetch<S: AsyncRead + AsyncWrite + Unpin>(&mut self, link: &mut Link<S>) -> Result<()> {
        let req = Request::doc_get(DocGetParams {
            name: APP_DOCUMENT.into(),
            on: None,
        });
        let Some(Response::DocGet(doc)) = link.call(req).await? else {
            return Err(Failure::Core);
        };
        self.docs
            .apply(document_key(), Document::from_reply(*doc)?)?;
        Ok(())
    }

    async fn attach<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
        target: Focus,
    ) -> Result<()> {
        self.pending_close = None;
        if self.focus.as_ref() == Some(&target) {
            return Ok(());
        }
        let cached = self
            .idle
            .iter()
            .position(|p| p.focus == target)
            .map(|i| self.idle.remove(i));
        if let Some(focus) = self.focus.take()
            && link.focus(self.channel, false).await?
        {
            self.idle.push(IdlePane {
                focus,
                channel: self.channel,
                size: self.size,
            });
            if self.idle.len() > MAX_IDLE {
                link.detach(self.idle.remove(0).channel).await?;
            }
        }
        self.channel = 0;
        if let Some(pane) = cached {
            if !link.focus(pane.channel, true).await? {
                return Ok(());
            }
            self.channel = pane.channel;
            self.focus = Some(target);
            // Android chooses the size after seeing this pane's active screen.
            self.size = pane.size;
            return Ok(());
        }
        if let Some(Response::TerminalAttach(attached)) = link
            .call(self.size.attach(target.terminal.clone(), false))
            .await?
        {
            if attached.terminal.address != target.terminal
                || attached.terminal.created_ms != target.created
            {
                return Err(Failure::Core);
            }
            link.session.claim_channel(attached.channel)?;
            if link.focus(attached.channel, true).await? {
                self.channel = attached.channel;
                self.focus = Some(target);
            }
        }
        Ok(())
    }

    fn can_start_first(&self) -> bool {
        self.docs
            .get(&document_key())
            .is_some_and(|doc| self.layout.can_start_first(doc))
    }

    fn can_create_workspace(&self) -> bool {
        self.docs
            .get(&document_key())
            .is_some_and(|doc| self.layout.can_add_workspace(doc))
    }

    async fn start_first<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
        home: Option<String>,
    ) -> Result<()> {
        // A round trip reads events queued on the socket during the SSH home lookup.
        self.fetch(link).await?;
        self.refresh(link).await?;
        if self.can_start_first() {
            self.create_shell(link, None, Some("Home"), home).await?;
            if self.focus.is_some() {
                return Ok(());
            }
            // A concurrent client may have won the versioned write. Never replay it.
            self.fetch(link).await?;
            self.refresh(link).await?;
        }
        self.layout = Layout::read(&self.snapshot, &self.docs, "", true)?;
        if let Some(target) = self.layout.resolve(&Focus::default(), true) {
            self.attach(link, target).await?;
        }
        if self.focus.is_none() && self.layout.spaces.is_empty() {
            self.notice.get_or_insert("Cannot create workspace");
        }
        Ok(())
    }

    async fn create_shell<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
        nonce: Option<&str>,
        workspace: Option<&str>,
        directory: Option<String>,
    ) -> Result<()> {
        self.notice = Some(if workspace.is_some() {
            "Cannot create workspace"
        } else {
            "Cannot create a tab in this workspace"
        });
        if workspace.is_some() && !self.can_create_workspace() {
            return Ok(());
        }
        let set_folder = self.focus.is_none() || directory.is_some();
        let (after, cwd) = match &self.focus {
            Some(focus) if workspace.is_some() || self.layout.shared() => {
                let Some(source) = self.snapshot.terminal(&focus.terminal) else {
                    return Ok(());
                };
                let cwd = directory.or_else(|| layout::pane_cwd(source));
                (focus.tab.clone(), cwd)
            }
            None if workspace.is_some() => (String::new(), directory),
            _ => return Ok(()),
        };
        let request = Request::terminal_run(herdr_protocol::hc::generated::TerminalRunParams {
            cwd,
            // Only automatic startup needs a unique live name across concurrent clients.
            name: nonce.is_none().then(|| "home".into()),
            keep: Some(true),
            wait: Some(false),
            env: Some(
                [
                    ("TERM".into(), "xterm-256color".into()),
                    ("COLORTERM".into(), "truecolor".into()),
                    ("TERM_PROGRAM".into(), "ChouTerm".into()),
                ]
                .into(),
            ),
            ..Default::default()
        });
        let Some(Response::TerminalRun(created)) = link.call(request).await? else {
            if nonce.is_none() {
                self.notice = None;
            }
            return Ok(());
        };
        self.notice = Some("Shell created but layout changed. Check Herdr before retrying.");
        let address = created.address.clone();
        let created_ms = created.created_ms;
        let folder = created.cwd.clone();
        self.snapshot.insert_created(
            serde_json::from_value(serde_json::to_value(created).map_err(|_| Failure::Core)?)
                .map_err(|_| Failure::Core)?,
        )?;
        let nonce = nonce.map_or_else(|| format!("first-{address}-{created_ms}"), str::to_owned);
        let tab_id = format!("chouterm-tab-{nonce}");
        let node = format!("chouterm-pane-{nonce}");
        let tab = herdr_protocol::hc::edits::terminal_tab(&tab_id, "", &node, &address);
        let space = if workspace.is_some() {
            format!("chouterm-space-{nonce}")
        } else {
            self.layout.space.clone()
        };
        let Some(params) = self
            .docs
            .get(&document_key())
            .and_then(|doc| match workspace {
                Some(name) => {
                    self.layout
                        .add_workspace(doc, &space, name, tab, set_folder.then_some(folder))
                }
                None => self.layout.insert_tab(doc, &after, tab),
            })
        else {
            return Ok(());
        };
        if !matches!(
            link.call(Request::doc_set(params)).await?,
            Some(Response::DocSet(_))
        ) {
            return Ok(());
        }
        self.fetch(link).await?;
        self.reload_layout(link).await?;
        let target = Focus {
            space,
            tab: tab_id,
            pane: node,
            terminal: address,
            created: created_ms,
        };
        if self.layout.switch(&target) {
            self.attach(link, target).await?;
            self.notice = self
                .focus
                .is_none()
                .then_some("Shell created but unavailable");
        }
        Ok(())
    }

    async fn publish(&mut self, tx: &mpsc::Sender<Vec<u8>>) -> Result<()> {
        let mut packet = vec![0];
        let alerts = self.alerts.drain();
        let mut metadata = json!({
            "idle": self.idle.iter().map(|p| p.channel).collect::<Vec<_>>(),
            "layout": self.layout, "focus": self.focus,
            "canCreateWorkspace": self.can_create_workspace(),
            "channel": self.channel, "notice": self.notice.take(),
            "alerts": alerts, "deliveries": std::mem::take(&mut self.delivered)
        });
        serde_json::to_writer(&mut packet, &metadata).map_err(|_| Failure::Core)?;
        if packet.len() > 1024 * 1024 {
            // Other workspaces must not disconnect an otherwise usable active workspace.
            let spaces = metadata["layout"]["spaces"]
                .as_array_mut()
                .ok_or(Failure::Core)?;
            spaces.retain(|space| space["id"] == self.layout.space);
            if metadata["notice"].is_null() {
                metadata["notice"] =
                    json!("Workspace list too large. Showing the current workspace only.");
            }
            packet.truncate(1);
            serde_json::to_writer(&mut packet, &metadata).map_err(|_| Failure::Core)?;
            if packet.len() > 1024 * 1024 {
                return Err(Failure::Core);
            }
        }
        tx.send(packet).await.map_err(|_| Failure::Transport)
    }

    async fn refresh<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
    ) -> Result<bool> {
        let mut dirty = false;
        // Fetching a document or attaching a successor can also receive events.
        loop {
            let items = link.session.take_channel(self.events)?;
            if items.is_empty() {
                return Ok(dirty);
            }
            dirty |= self.apply_events(link, items).await?;
        }
    }

    async fn apply_events<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
        items: Vec<StreamItem>,
    ) -> Result<bool> {
        let mut fetch = false;
        let mut changed = false;
        let mut detached = false;
        for item in items {
            let StreamItem::Data(bytes) = item else {
                return Err(Failure::Transport);
            };
            for event in self.decoder.push(&bytes)? {
                let old_seq = self.snapshot.seq();
                let updates = self.snapshot.apply(event.clone())?;
                self.alerts.observe(&event, &self.snapshot, old_seq);
                fetch |= updates.refetch_documents
                    || updates
                        .documents
                        .iter()
                        .any(|(key, _)| key == &document_key());
                changed |= updates.terminals;
                if self
                    .pending_close
                    .as_ref()
                    .is_some_and(|f| updates.restarted.contains(&f.terminal))
                {
                    self.pending_close = None;
                }
                for i in (0..self.idle.len()).rev() {
                    if updates.restarted.contains(&self.idle[i].focus.terminal) {
                        link.detach(self.idle.remove(i).channel).await?;
                        detached = true;
                    }
                }
                if self
                    .focus
                    .as_ref()
                    .is_some_and(|f| updates.restarted.contains(&f.terminal))
                {
                    link.detach(self.channel).await?;
                    self.channel = 0;
                    self.focus = None;
                    detached = true;
                    changed = true;
                }
            }
            link.credit(self.events, bytes.len()).await?;
        }
        if fetch {
            self.fetch(link).await?;
        }
        if !fetch && !changed && !detached && !self.alerts.has_pending() {
            return Ok(false);
        }
        Ok(self.reload_layout(link).await? || detached || self.alerts.has_pending())
    }

    async fn reload_layout<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
    ) -> Result<bool> {
        let mut detached = false;
        let mut next = Layout::read(&self.snapshot, &self.docs, &self.layout.space, false)?;
        for i in (0..self.idle.len()).rev() {
            if !next.contains(&self.idle[i].focus) {
                link.detach(self.idle.remove(i).channel).await?;
                detached = true;
            }
        }
        if let Some(closed) = self.focus.as_ref().or(self.pending_close.as_ref())
            && !next.contains(closed)
        {
            let exited = self
                .snapshot
                .terminal(&closed.terminal)
                .is_none_or(|t| t.state == "finished" && t.created_ms == closed.created);
            let mut target = exited
                .then(|| self.layout.after_exit(closed, &next))
                .flatten();
            if let Some(focus) = &target
                && focus.tab != closed.tab
                && let Some(last) = self.idle.iter().rev().find(|p| {
                    p.focus.space == focus.space
                        && p.focus.tab == focus.tab
                        && self.layout.contains(&p.focus)
                })
            {
                target = Some(last.focus.clone());
            }
            if exited && target.is_none() {
                target = next.resume_if_empty(&self.layout, self.idle.last().map(|p| &p.focus));
            }
            link.detach(self.channel).await?;
            self.channel = 0;
            self.focus = None;
            self.pending_close = None;
            self.layout = next;
            if let Some(target) = target {
                self.attach(link, target.clone()).await?;
                if self.focus.is_none() {
                    self.pending_close = Some(target);
                }
            }
            return Ok(true);
        }
        let dirty = self.layout != next;
        self.layout = next;
        Ok(dirty || detached)
    }

    fn finish_delivery(&mut self, nonce: String, reason: &'static str) {
        self.delivered.push(Delivered {
            nonce,
            ok: reason == "sent",
            reason,
        });
    }

    // Typing goes only to the agent the phone chose, identified by terminal and
    // creation time. A restarted terminal under the same address is refused.
    async fn deliver<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
        target: Focus,
        text: String,
        nonce: String,
    ) -> Result<()> {
        if nonce.is_empty() || nonce.len() > 64 {
            return Ok(());
        }
        if text.is_empty()
            || text.len() > MAX_DELIVERY_BYTES
            || self.deliveries.len() >= MAX_DELIVERIES
        {
            self.finish_delivery(nonce, "rejected");
            return Ok(());
        }
        if !self.layout.has_agent(&target) {
            self.finish_delivery(nonce, "unavailable");
            return Ok(());
        }
        let terminal = link
            .call(Request::terminal_get(TerminalGetParams {
                terminal: target.terminal.clone(),
                ..Default::default()
            }))
            .await?;
        if !matches!(terminal, Some(Response::TerminalGet(t)) if t.address == target.terminal
            && t.created_ms == target.created && t.state == "live")
        {
            self.finish_delivery(nonce, "unavailable");
            return Ok(());
        }
        let id = link
            .start(Request::terminal_send(TerminalSendParams {
                terminal: target.terminal,
                text,
                ..Default::default()
            }))
            .await?;
        self.deliveries.insert(
            id,
            Delivery {
                nonce,
                deadline: Instant::now() + DELIVERY_DEADLINE,
            },
        );
        Ok(())
    }

    async fn settle_deliveries<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
    ) -> Result<bool> {
        let before = self.delivered.len();
        for (id, reply) in std::mem::take(&mut link.parked) {
            if let Some(delivery) = self.deliveries.remove(&id) {
                self.finish_delivery(delivery.nonce, delivery_reason(reply));
            }
        }
        let now = Instant::now();
        let expired: Vec<u64> = self
            .deliveries
            .iter()
            .filter(|(_, d)| d.deadline <= now)
            .map(|(id, _)| *id)
            .collect();
        for id in expired {
            link.cancel(id).await?;
            if let Some(delivery) = self.deliveries.remove(&id) {
                self.finish_delivery(delivery.nonce, "unknown");
            }
        }
        Ok(self.delivered.len() != before)
    }

    fn next_delivery_deadline(&self) -> Option<Instant> {
        self.deliveries.values().map(|d| d.deadline).min()
    }

    async fn close_tab<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
        mut panes: Vec<Focus>,
        version: u64,
        channel: u32,
    ) -> Result<()> {
        self.fetch(link).await?;
        self.refresh(link).await?;
        self.notice = Some("Layout changed. Close cancelled.");
        let Some(write) = self
            .docs
            .get(&document_key())
            .filter(|_| channel != 0 && self.channel == channel)
            .and_then(|doc| self.layout.close_tab(doc, version, &panes))
        else {
            self.reload_layout(link).await?;
            return Ok(());
        };
        // Finish the active pane last so intermediate exits don't steal focus.
        panes.sort_by_key(|p| Some(p) == self.focus.as_ref());
        for (i, pane) in panes.iter().enumerate() {
            let terminal = link
                .call(Request::terminal_get(TerminalGetParams {
                    terminal: pane.terminal.clone(),
                    ..Default::default()
                }))
                .await?;
            self.refresh(link).await?;
            if self.layout.version != version
                || !self.layout.contains(pane)
                || !matches!(terminal, Some(Response::TerminalGet(t)) if t.address == pane.terminal
                    && t.created_ms == pane.created && t.state == "live")
                || !matches!(
                    link.call(Request::terminal_kill(TerminalKillParams {
                        terminal: pane.terminal.clone(),
                        ..Default::default()
                    }))
                    .await?,
                    Some(Response::TerminalKill(t)) if t.address == pane.terminal
                        && t.created_ms == pane.created && t.state == "finished"
                )
            {
                self.refresh(link).await?;
                self.fetch(link).await?;
                self.reload_layout(link).await?;
                self.notice = Some(if i == 0 {
                    "Could not close tab."
                } else {
                    "Only some panes closed."
                });
                return Ok(());
            }
        }
        self.notice = None;
        if !matches!(
            link.call(Request::doc_set(write)).await?,
            Some(Response::DocSet(_))
        ) {
            self.notice = Some("Shells closed. The desktop layout changed.");
        }
        self.refresh(link).await?;
        self.fetch(link).await?;
        self.reload_layout(link).await?;
        Ok(())
    }

    async fn run<S: AsyncRead + AsyncWrite + Unpin>(
        &mut self,
        link: &mut Link<S>,
        mut rx: mpsc::Receiver<Input>,
        tx: mpsc::Sender<Vec<u8>>,
    ) -> Result<()> {
        let mut dirty = true;
        loop {
            dirty |= self.refresh(link).await?;
            dirty |= self.settle_deliveries(link).await?;
            if dirty {
                self.publish(&tx).await?;
                dirty = false;
            }
            for channel in std::iter::once(self.channel)
                .chain(self.idle.iter().map(|p| p.channel))
                .filter(|&c| c != 0)
                .collect::<Vec<_>>()
            {
                for item in link.session.take_channel(channel)? {
                    match item {
                        StreamItem::Data(bytes) => {
                            let mut packet = Vec::with_capacity(bytes.len() + 5);
                            if channel == self.channel {
                                packet.push(1);
                            } else {
                                packet.push(2);
                                packet.extend_from_slice(&channel.to_le_bytes());
                            }
                            packet.extend_from_slice(&bytes);
                            tx.send(packet).await.map_err(|_| Failure::Transport)?;
                            link.credit(channel, bytes.len()).await?;
                        }
                        StreamItem::Closed(_) => {
                            link.detach(channel).await?;
                            if channel == self.channel {
                                self.channel = 0;
                                // CLOSE can arrive before the terminal-finished event.
                                self.pending_close = self.focus.take();
                            } else {
                                self.idle.retain(|p| p.channel != channel);
                            }
                            self.publish(&tx).await?;
                            break;
                        }
                    }
                }
            }
            let deadline = self.next_delivery_deadline();
            let command = tokio::select! {
                incoming = link.receive() => { incoming?; continue; }
                () = tokio::time::sleep_until(deadline.unwrap_or_else(Instant::now)),
                    if deadline.is_some() => continue,
                command = rx.recv() => command,
            };
            match command {
                None => return Ok(()),
                Some(Input::Data(channel, bytes)) => {
                    if channel != 0 && channel == self.channel {
                        link.frame(channel, Kind::Data, bytes).await?;
                    }
                }
                Some(Input::Insert(channel, bytes, done)) => {
                    if channel != 0 && channel == self.channel && !done.is_closed() {
                        link.frame(channel, Kind::Data, bytes).await?;
                        let _ = done.send(());
                    }
                }
                Some(Input::Resize(size)) => {
                    let next = geometry(size)?;
                    if next.columns == self.size.columns
                        && next.rows == self.size.rows
                        && next.cell == self.size.cell
                    {
                        continue;
                    }
                    self.size = next;
                    if self.channel != 0 {
                        for (kind, data) in self.size.updates()? {
                            link.frame(self.channel, kind, data).await?;
                        }
                    }
                }
                Some(Input::Select(Selection::Focus {
                    target,
                    channel,
                    version,
                })) => {
                    if channel == self.channel
                        && version == self.layout.version
                        && self.layout.switch(&target)
                    {
                        self.attach(link, target).await?;
                    } else {
                        self.notice = Some("Pane unavailable");
                    }
                    dirty = true;
                }
                Some(Input::Select(Selection::Action {
                    action,
                    channel,
                    version,
                    nonce,
                    name,
                    cwd,
                })) => {
                    if channel != self.channel
                        || version != self.layout.version
                        || (channel == 0 && action != "new_workspace")
                    {
                        self.notice = Some("Layout changed. Shortcut cancelled.");
                    } else if action == "new_tab" {
                        self.create_shell(link, Some(&nonce), None, None).await?;
                    } else if action == "new_workspace" {
                        if let Some(name) = name.as_deref().map(str::trim).filter(|n| {
                            !n.is_empty()
                                && n.chars().count() <= 160
                                && !n.chars().any(char::is_control)
                        }) {
                            self.create_shell(link, Some(&nonce), Some(name), cwd)
                                .await?;
                        } else {
                            self.notice = Some("Invalid workspace name");
                        }
                    } else {
                        self.notice = Some("Unknown shortcut");
                    }
                    dirty = true;
                }
                Some(Input::Select(Selection::Close {
                    close,
                    channel,
                    version,
                })) => {
                    self.close_tab(link, close, version, channel).await?;
                    dirty = true;
                }
                Some(Input::Select(Selection::Transfer {
                    source,
                    destination,
                    version,
                    channel,
                })) => {
                    let params = self
                        .docs
                        .get(&document_key())
                        .filter(|_| channel != 0 && channel == self.channel)
                        .and_then(|d| self.layout.transfer(d, version, &source, &destination));
                    self.notice = Some("Layout changed. Move cancelled.");
                    if let Some(params) = params {
                        if matches!(
                            link.call(Request::doc_set(params)).await?,
                            Some(Response::DocSet(_))
                        ) {
                            // The attachment belongs to the terminal, independent of its workspace.
                            let moved = |f: &Focus| f.space == source.space && f.tab == source.tab;
                            if let Some(focus) = self.focus.as_mut().filter(|f| moved(f)) {
                                focus.space.clone_from(&destination);
                                self.layout.space.clone_from(&destination);
                            }
                            for pane in &mut self.idle {
                                if moved(&pane.focus) {
                                    pane.focus.space.clone_from(&destination);
                                }
                            }
                            self.notice = None;
                        }
                        self.fetch(link).await?;
                        self.reload_layout(link).await?;
                    }
                    dirty = true;
                }
                Some(Input::Select(Selection::Rename {
                    space,
                    tab,
                    name,
                    version,
                    channel,
                })) => {
                    let trimmed = name.trim();
                    if trimmed.is_empty()
                        || trimmed.chars().count() > 160
                        || trimmed.chars().any(char::is_control)
                    {
                        self.notice = Some("Invalid name");
                    } else {
                        let params = self
                            .docs
                            .get(&document_key())
                            .filter(|_| channel != 0 && channel == self.channel)
                            .and_then(|d| match tab.as_deref() {
                                Some(tab) => self.layout.rename_tab(d, version, &space, tab, trimmed),
                                None => self.layout.rename_workspace(d, version, &space, trimmed),
                            });
                        self.notice = Some("Layout changed. Rename cancelled.");
                        if let Some(params) = params {
                            if matches!(
                                link.call(Request::doc_set(params)).await?,
                                Some(Response::DocSet(_))
                            ) {
                                self.notice = None;
                            }
                            self.fetch(link).await?;
                            self.reload_layout(link).await?;
                        }
                    }
                    dirty = true;
                }
                Some(Input::Select(Selection::Deliver {
                    deliver,
                    text,
                    nonce,
                })) => {
                    self.deliver(link, deliver, text, nonce).await?;
                    dirty = true;
                }
                Some(Input::Select(Selection::Move {
                    from,
                    to,
                    version,
                    channel,
                })) => {
                    let params = self
                        .docs
                        .get(&document_key())
                        .filter(|_| channel != 0 && channel == self.channel)
                        .and_then(|d| self.layout.reorder(d, version, &from, &to));
                    if let Some(params) = params {
                        if !matches!(
                            link.call(Request::doc_set(params)).await?,
                            Some(Response::DocSet(_))
                        ) {
                            self.notice = Some("Layout changed. Move cancelled.");
                        }
                        self.fetch(link).await?;
                        self.reload_layout(link).await?;
                    } else {
                        self.notice = Some("Layout changed. Move cancelled.");
                    }
                    dirty = true;
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use herdr_protocol::hc::{generated::METHODS, wire::Frame};

    async fn handshake(peer: &mut tokio::io::DuplexStream) {
        let hello = json!({"jsonrpc":"2.0","id":0,"result":{
            "generation":1,"version":"0.1.22","framed":true,
            "core":{"id":"a","name":"test"},"methods":METHODS,"features":[]
        }});
        let mut line = vec![0; Session::hello_request().len()];
        peer.read_exact(&mut line).await.unwrap();
        peer.write_all(format!("{hello}\n").as_bytes())
            .await
            .unwrap();
    }

    async fn next_request(peer: &mut tokio::io::DuplexStream) -> serde_json::Value {
        loop {
            let channel = peer.read_u32_le().await.unwrap();
            let _kind = peer.read_u8().await.unwrap();
            let mut payload = vec![0; peer.read_u32_le().await.unwrap() as usize];
            peer.read_exact(&mut payload).await.unwrap();
            if channel == 0 {
                return serde_json::from_slice::<serde_json::Value>(&payload).unwrap();
            }
        }
    }

    #[tokio::test]
    async fn close_checks_channel_and_stops_before_killing_a_restarted_pane() {
        let (stream, mut peer) = tokio::io::duplex(8192);
        let mut link = Link::new(stream);
        let server = async {
            handshake(&mut peer).await;
            let shell = |id, created, state| {
                json!({"address":id,"labels":{},"argv":["sh"],"cwd":"/tmp",
                "state":state,"created_ms":created,"screen":"exact","cols":80,"rows":24})
            };
            let a = shell("a", 1, "live");
            let b = shell("b", 1, "live");
            let doc = json!({"version":4,"value":{"spaces":[{"id":"work","tabs":[{"id":"split",
                "root":{"children":[{"id":"one","content":{"terminal":"a"}},{"id":"two","content":{"terminal":"b"}}]}}]}]}});
            for (method, terminal, result) in [
                (
                    "events.subscribe",
                    None,
                    json!({"channel":1,"seq":0,"terminals":[a,b]}),
                ),
                ("doc.get", None, doc.clone()),
                (
                    "terminal.attach",
                    Some("a"),
                    json!({"channel":2,"terminal":a}),
                ),
                ("doc.get", None, doc.clone()),
                ("doc.get", None, doc.clone()),
                ("terminal.get", Some("b"), b),
                ("terminal.kill", Some("b"), shell("b", 1, "finished")),
                ("terminal.get", Some("a"), shell("a", 2, "live")),
                ("doc.get", None, doc),
            ] {
                let request = next_request(&mut peer).await;
                assert_eq!(request["method"], method);
                if let Some(expected) = terminal {
                    assert_eq!(request["params"]["terminal"], expected);
                }
                let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":result});
                peer.write_all(
                    &Frame {
                        channel: 0,
                        kind: Kind::Data,
                        payload: reply.to_string().into_bytes(),
                    }
                    .encode()
                    .unwrap(),
                )
                .await
                .unwrap();
            }
        };
        let client = async {
            let size = PtySize {
                cols: 80,
                rows: 24,
                width: 640,
                height: 384,
            };
            let mut viewer = Viewer::new(&mut link, size, None, Some(Focus::default()))
                .await
                .unwrap();
            let panes = ["one", "two"].map(|id| {
                viewer
                    .layout
                    .resolve(
                        &Focus {
                            space: "work".into(),
                            tab: "split".into(),
                            pane: id.into(),
                            ..Default::default()
                        },
                        false,
                    )
                    .unwrap()
            });
            viewer
                .close_tab(&mut link, panes.to_vec(), 4, 99)
                .await
                .unwrap();
            assert_eq!(viewer.notice, Some("Layout changed. Close cancelled."));
            viewer
                .close_tab(&mut link, panes.to_vec(), 4, 2)
                .await
                .unwrap();
            assert_eq!(viewer.notice, Some("Only some panes closed."));
        };
        tokio::join!(client, server);
    }

    #[tokio::test]
    async fn new_tab_opens_beside_the_source_in_the_focused_panes_directory() {
        check_shell_directory(None, None).await;
    }

    #[tokio::test]
    async fn new_workspace_uses_the_focused_panes_directory() {
        check_shell_directory(Some("my repo"), None).await;
    }

    #[tokio::test]
    async fn project_workspace_overrides_the_focused_directory_and_sets_its_folder() {
        check_shell_directory(Some("app"), Some("/projects/my app")).await;
    }

    async fn check_shell_directory(workspace: Option<&str>, project: Option<&str>) {
        let (stream, mut peer) = tokio::io::duplex(8192);
        let mut link = Link::new(stream);
        let server = async {
            handshake(&mut peer).await;
            let shell = |id| {
                json!({"address":id,"labels":{},"argv":["sh"],"cwd":"/home/test",
                    "state":"live","created_ms":1,"screen":"exact","cols":80,"rows":24})
            };
            let mut focused = shell("b");
            focused["foreground"] =
                json!({"pid":42,"argv":["sh"],"name":"sh","cwd":"/work/my repo"});
            let doc = json!({"version":4,"value":{"spaces":[{"id":"work","tabs":[
                {"id":"split","root":{"children":[{"id":"left","content":{"terminal":"a"}},
                    {"id":"right","content":{"terminal":"b"}}]}},
                {"id":"next","root":{"id":"other","content":{"terminal":"c"}}}
            ]}]}});
            let cwd = project.unwrap_or("/work/my repo");
            let mut created = shell("d");
            created["cwd"] = json!(cwd);
            for (method, result) in [
                (
                    "events.subscribe",
                    json!({"channel":1,"seq":0,"terminals":[shell("a"),focused,shell("c")]}),
                ),
                ("doc.get", doc),
                ("terminal.attach", json!({"channel":2,"terminal":focused})),
                ("terminal.run", created),
            ] {
                let request = next_request(&mut peer).await;
                assert_eq!(request["method"], method);
                if method == "terminal.run" {
                    assert_eq!(request["params"]["cwd"], cwd);
                }
                let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":result});
                peer.write_all(
                    &Frame {
                        channel: 0,
                        kind: Kind::Data,
                        payload: reply.to_string().into_bytes(),
                    }
                    .encode()
                    .unwrap(),
                )
                .await
                .unwrap();
            }
            let request = next_request(&mut peer).await;
            assert_eq!(request["method"], "doc.set");
            let spaces = &request["params"]["value"]["spaces"];
            if let Some(name) = workspace {
                assert_eq!(spaces[1]["name"], name);
                assert_eq!(spaces[1]["folder"].as_str(), project);
                assert_eq!(spaces[1]["tabs"][0]["root"]["content"]["terminal"], "d");
                return;
            }
            let tabs = &spaces[0]["tabs"];
            assert_eq!(tabs[0]["id"], "split");
            assert_eq!(tabs[1]["root"]["content"]["terminal"], "d");
            assert_eq!(tabs[2]["id"], "next");
        };
        let client = async {
            let size = PtySize {
                cols: 80,
                rows: 24,
                width: 640,
                height: 384,
            };
            let hint = Focus {
                space: "work".into(),
                tab: "split".into(),
                pane: "right".into(),
                ..Default::default()
            };
            let mut viewer = Viewer::new(&mut link, size, None, Some(hint))
                .await
                .unwrap();
            viewer
                .create_shell(
                    &mut link,
                    Some("test"),
                    workspace,
                    project.map(str::to_owned),
                )
                .await
                .unwrap();
        };
        tokio::select! {
            () = server => (),
            () = client => panic!("tab creation ended before writing the layout"),
        }
    }

    #[tokio::test]
    async fn create_workspace_without_a_pane_preserves_the_empty_desktop_space() {
        let (stream, mut peer) = tokio::io::duplex(8192);
        let mut link = Link::new(stream);
        let server = async {
            handshake(&mut peer).await;
            let old = json!({"id":"old","tabs":[],"folder":"/old"});
            let mut value = json!({"spaces":[old]});
            let shell = json!({"address":"t2","labels":{},"argv":["sh"],"cwd":"/home/test",
                "state":"live","created_ms":2,"screen":"exact","cols":80,"rows":24});
            for step in 0..6 {
                let request = next_request(&mut peer).await;
                let (method, result) = match step {
                    0 => (
                        "events.subscribe",
                        json!({"channel":1,"seq":0,"terminals":[]}),
                    ),
                    1 => ("doc.get", json!({"version":4,"value":value})),
                    2 => ("terminal.run", shell.clone()),
                    3 => {
                        assert_eq!(request["params"]["version"], 4);
                        value = request["params"]["value"].clone();
                        assert_eq!(value["spaces"][0], old);
                        assert_eq!(value["spaces"][1]["name"], "Dev");
                        assert_eq!(value["spaces"][1]["folder"], "/home/test");
                        ("doc.set", json!({"version":5}))
                    }
                    4 => ("doc.get", json!({"version":5,"value":value})),
                    _ => ("terminal.attach", json!({"channel":2,"terminal":shell})),
                };
                assert_eq!(request["method"], method);
                let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":result});
                peer.write_all(
                    &Frame {
                        channel: 0,
                        kind: Kind::Data,
                        payload: reply.to_string().into_bytes(),
                    }
                    .encode()
                    .unwrap(),
                )
                .await
                .unwrap();
            }
        };
        let client = async {
            let size = PtySize {
                cols: 80,
                rows: 24,
                width: 640,
                height: 384,
            };
            let mut viewer = Viewer::new(&mut link, size, Some(Focus::default()), None)
                .await
                .unwrap();
            assert!(!viewer.can_start_first());
            let (commands, rx) = mpsc::channel(4);
            let (tx, mut output) = mpsc::channel(4);
            let task = tokio::spawn(async move { viewer.run(&mut link, rx, tx).await });
            let mut packet = async || {
                let bytes = output.recv().await.unwrap();
                serde_json::from_slice::<serde_json::Value>(&bytes[1..]).unwrap()
            };
            assert_eq!(packet().await["canCreateWorkspace"], true);
            for (action, version) in [("new_tab", 4), ("new_workspace", 3), ("new_workspace", 4)] {
                commands
                    .send(Input::Select(Selection::Action {
                        action: action.into(),
                        version,
                        channel: 0,
                        nonce: "test".into(),
                        name: Some("Dev".into()),
                        cwd: None,
                    }))
                    .await
                    .unwrap();
                let result = packet().await;
                if action == "new_workspace" && version == 4 {
                    assert_eq!(result["channel"], 2);
                    assert_eq!(result["focus"]["terminal"], "t2");
                    assert!(result["notice"].is_null());
                } else {
                    assert_eq!(result["channel"], 0);
                    assert!(result["notice"].is_string());
                }
            }
            drop(commands);
            task.await.unwrap().unwrap();
        };
        tokio::join!(client, server);
    }

    #[tokio::test]
    async fn first_connection_adopts_a_shell_started_during_home_lookup() {
        let (stream, mut peer) = tokio::io::duplex(8192);
        let mut link = Link::new(stream);
        let server = async {
            handshake(&mut peer).await;
            let shell = json!({"address":"t1","labels":{},"argv":["sh"],"cwd":"/tmp",
                "state":"live","created_ms":1,"screen":"exact","cols":80,"rows":24});
            let doc = json!({"version":0,"value":null});
            let frame = |channel, payload| {
                Frame {
                    channel,
                    kind: Kind::Data,
                    payload,
                }
                .encode()
                .unwrap()
            };
            for (step, (method, result)) in [
                (
                    "events.subscribe",
                    json!({"channel":1,"seq":0,"terminals":[]}),
                ),
                ("doc.get", doc.clone()),
                ("doc.get", doc),
                ("terminal.attach", json!({"channel":2,"terminal":shell})),
            ]
            .into_iter()
            .enumerate()
            {
                let request = next_request(&mut peer).await;
                assert_eq!(request["method"], method);
                if step == 2 {
                    let event = json!({"jsonrpc":"2.0","method":"event","params":{
                        "seq":1,"type":"created","terminal":"t1","data":shell}});
                    peer.write_all(&frame(1, format!("{event}\n").into_bytes()))
                        .await
                        .unwrap();
                }
                let reply = json!({"jsonrpc":"2.0","id":request["id"],"result":result});
                peer.write_all(&frame(0, reply.to_string().into_bytes()))
                    .await
                    .unwrap();
            }
        };
        let client = async {
            let size = PtySize {
                cols: 80,
                rows: 24,
                width: 640,
                height: 384,
            };
            let mut viewer = Viewer::new(&mut link, size, None, Some(Focus::default()))
                .await
                .unwrap();
            assert!(viewer.can_start_first());
            viewer
                .start_first(&mut link, Some("/home/test".into()))
                .await
                .unwrap();
            assert_eq!(viewer.focus.unwrap().terminal, "t1");
        };
        tokio::join!(client, server);
    }

    async fn reply(peer: &mut tokio::io::DuplexStream, id: &serde_json::Value, body: serde_json::Value) {
        let mut reply = json!({"jsonrpc":"2.0","id":id});
        if let Some(kind) = body.get("error_kind") {
            reply["error"] = json!({"code":-32000,"message":kind,"data":{"kind":kind}});
        } else {
            reply["result"] = body;
        }
        peer.write_all(
            &Frame {
                channel: 0,
                kind: Kind::Data,
                payload: reply.to_string().into_bytes(),
            }
            .encode()
            .unwrap(),
        )
        .await
        .unwrap();
    }

    async fn expect(peer: &mut tokio::io::DuplexStream, method: &str) -> serde_json::Value {
        let request = next_request(peer).await;
        assert_eq!(request["method"], method);
        request
    }

    #[tokio::test]
    async fn delivery_types_into_the_chosen_agent_without_blocking_other_calls() {
        let (stream, mut peer) = tokio::io::duplex(65536);
        let mut link = Link::new(stream);
        let terminal = |id, argv: &str, created| {
            json!({"address":id,"labels":{},"argv":[argv],"cwd":"/tmp",
                "state":"live","created_ms":created,"screen":"exact","cols":80,"rows":24})
        };
        let shell = terminal("a", "sh", 1);
        let agent = terminal("b", "claude", 1);
        let doc = json!({"version":4,"value":{"spaces":[
            {"id":"work","tabs":[{"id":"t1","root":{"id":"one","content":{"terminal":"a"}}}]},
            {"id":"ai","tabs":[{"id":"t2","root":{"id":"two","content":{"terminal":"b"}}}]}
        ]}});
        let server = async {
            handshake(&mut peer).await;
            let r = expect(&mut peer, "events.subscribe").await;
            reply(&mut peer, &r["id"], json!({"channel":1,"seq":0,"terminals":[shell, agent]})).await;
            let r = expect(&mut peer, "doc.get").await;
            reply(&mut peer, &r["id"], doc.clone()).await;
            let r = expect(&mut peer, "terminal.attach").await;
            assert_eq!(r["params"]["terminal"], "a");
            reply(&mut peer, &r["id"], json!({"channel":2,"terminal":shell})).await;

            // Sent, while an unrelated call runs before the reply arrives.
            let r = expect(&mut peer, "terminal.get").await;
            assert_eq!(r["params"]["terminal"], "b");
            reply(&mut peer, &r["id"], agent.clone()).await;
            let send = expect(&mut peer, "terminal.send").await;
            assert_eq!(send["params"]["terminal"], "b");
            assert_eq!(send["params"]["text"], "fix the build");
            assert!(send["params"].get("force").is_none());
            let r = expect(&mut peer, "doc.get").await;
            reply(&mut peer, &send["id"], json!({"turn":3})).await;
            reply(&mut peer, &r["id"], doc.clone()).await;

            // Blocked agents are refused by Herdr.
            let r = expect(&mut peer, "terminal.get").await;
            reply(&mut peer, &r["id"], agent.clone()).await;
            let r = expect(&mut peer, "terminal.send").await;
            reply(&mut peer, &r["id"], json!({"error_kind":"blocked"})).await;

            // A terminal restarted under the same address is never typed into.
            let r = expect(&mut peer, "terminal.get").await;
            reply(&mut peer, &r["id"], terminal("b", "claude", 9)).await;

            // A reply after the delivery timed out is swallowed.
            let r = expect(&mut peer, "terminal.get").await;
            reply(&mut peer, &r["id"], agent.clone()).await;
            let late = expect(&mut peer, "terminal.send").await;
            let r = expect(&mut peer, "doc.get").await;
            reply(&mut peer, &late["id"], json!({"turn":4})).await;
            reply(&mut peer, &r["id"], doc.clone()).await;
        };
        let client = async {
            let size = PtySize {
                cols: 80,
                rows: 24,
                width: 640,
                height: 384,
            };
            let mut viewer = Viewer::new(&mut link, size, None, Some(Focus::default()))
                .await
                .unwrap();
            let target = Focus {
                space: "ai".into(),
                tab: "t2".into(),
                pane: "two".into(),
                terminal: "b".into(),
                created: 1,
            };
            let outcome = |viewer: &mut Viewer| {
                std::mem::take(&mut viewer.delivered)
                    .into_iter()
                    .map(|d| (d.nonce, d.ok, d.reason))
                    .collect::<Vec<_>>()
            };

            viewer
                .deliver(&mut link, target.clone(), "fix the build".into(), "n1".into())
                .await
                .unwrap();
            assert!(outcome(&mut viewer).is_empty());
            viewer.fetch(&mut link).await.unwrap();
            assert!(viewer.settle_deliveries(&mut link).await.unwrap());
            assert_eq!(outcome(&mut viewer), [("n1".into(), true, "sent")]);
            assert!(!viewer.settle_deliveries(&mut link).await.unwrap());

            viewer
                .deliver(&mut link, target.clone(), "again".into(), "n2".into())
                .await
                .unwrap();
            while viewer.deliveries.len() == 1 {
                link.receive().await.unwrap();
                viewer.settle_deliveries(&mut link).await.unwrap();
            }
            assert_eq!(outcome(&mut viewer), [("n2".into(), false, "blocked")]);

            let stale = Focus {
                created: 2,
                ..target.clone()
            };
            let shell_pane = Focus {
                space: "work".into(),
                tab: "t1".into(),
                pane: "one".into(),
                terminal: "a".into(),
                created: 1,
            };
            for (focus, text, nonce) in [
                (stale, "x", "n3"),
                (shell_pane, "x", "n4"),
                (target.clone(), "", "n5"),
            ] {
                viewer
                    .deliver(&mut link, focus, text.into(), nonce.into())
                    .await
                    .unwrap();
            }
            viewer
                .deliver(&mut link, target.clone(), "x".into(), "n6".into())
                .await
                .unwrap();
            assert_eq!(
                outcome(&mut viewer),
                [
                    ("n3".into(), false, "unavailable"),
                    ("n4".into(), false, "unavailable"),
                    ("n5".into(), false, "rejected"),
                    ("n6".into(), false, "unavailable"),
                ]
            );

            viewer
                .deliver(&mut link, target, "late".into(), "n7".into())
                .await
                .unwrap();
            for delivery in viewer.deliveries.values_mut() {
                delivery.deadline = Instant::now();
            }
            assert!(viewer.settle_deliveries(&mut link).await.unwrap());
            assert_eq!(outcome(&mut viewer), [("n7".into(), false, "unknown")]);
            assert!(link.background.is_empty());
            viewer.fetch(&mut link).await.unwrap();
            assert!(!viewer.settle_deliveries(&mut link).await.unwrap());
        };
        tokio::join!(client, server);
    }

    #[tokio::test]
    async fn close_with_attach_reply_only_retires_that_channel() {
        let (stream, _peer) = tokio::io::duplex(1024);
        let mut link = Link::new(stream);
        let hello = json!({"jsonrpc":"2.0","id":0,"result":{
            "generation":1,"version":"0.1.22","framed":true,
            "core":{"id":"a","name":"test"},"methods":METHODS,"features":[]
        }});
        link.session
            .receive(format!("{hello}\n").as_bytes())
            .unwrap();
        for channel in [7, 8] {
            let terminal = format!("t{channel}");
            let request = Geometry::new(80, 24, [8, 16])
                .unwrap()
                .attach(terminal.clone(), false);
            let (id, _) = link.session.request(request).unwrap();
            let reply = json!({"jsonrpc":"2.0","id":id,"result":{"channel":channel,
                "terminal":{"address":terminal,"labels":{},"argv":["sh"],"cwd":"/tmp",
                    "state":"live","created_ms":1,"screen":"exact","cols":80,"rows":24}}});
            let mut packet = Frame {
                channel: 0,
                kind: Kind::Data,
                payload: reply.to_string().into_bytes(),
            }
            .encode()
            .unwrap();
            if channel == 7 {
                packet.extend(
                    Frame {
                        channel,
                        kind: Kind::Close,
                        payload: vec![],
                    }
                    .encode()
                    .unwrap(),
                );
            }
            link.session.receive(&packet).unwrap();
            link.session.claim_channel(channel).unwrap();
            assert_eq!(link.focus(channel, true).await.unwrap(), channel == 8);
        }
    }

    #[test]
    fn status_tracker_alerts_on_done_and_attention_transitions_only() {
        use herdr_protocol::hc::generated::SubscribeResult;

        let terminal_json = |addr: &str, created: u64, status: Option<(&str, &str, &str)>, reported: bool| {
            let status_val = status.map(|(state, title, msg)| {
                json!({"state": state, "title": title, "msg": msg})
            });
            json!({
                "address": addr,
                "labels": {},
                "argv": ["claude"],
                "cwd": "/tmp",
                "state": "live",
                "created_ms": created,
                "screen": "exact",
                "cols": 80,
                "rows": 24,
                "reported": reported,
                "status": status_val
            })
        };

        let sub: SubscribeResult = serde_json::from_value(json!({
            "channel": 1,
            "seq": 10,
            "terminals": [
                terminal_json("t1", 100, Some(("done", "Init", "Already done")), true),
                terminal_json("t2", 200, Some(("working", "Agent", "Running")), true),
                terminal_json("t3", 300, None, false),
            ]
        }))
        .unwrap();

        let mut snapshot = Snapshot::new(sub).unwrap();
        let mut tracker = StatusTracker::from_snapshot(&snapshot);
        // Initial snapshot is baseline: no alerts emitted.
        assert!(tracker.drain().is_empty());

        let mut push = |notification: Notification| -> Vec<CoreAlert> {
            let old = snapshot.seq();
            snapshot.apply(notification.clone()).unwrap();
            tracker.observe(&notification, &snapshot, old);
            tracker.drain()
        };

        let status_event = |seq: u64, addr: &str, state: &str, title: &str, msg: &str| {
            Notification::Event(herdr_protocol::hc::events::Event {
                seq,
                kind: "status".into(),
                terminal: Some(addr.into()),
                machine: None,
                data: json!({
                    "reported": true,
                    "records": {},
                    "status": {"state": state, "title": title, "msg": msg}
                }),
            })
        };

        // Repeat done report on t1 (already done in initial snapshot) is ignored.
        assert!(push(status_event(11, "t1", "done", "Init", "Still done")).is_empty());

        // Turn counter advance alone produces no alert.
        assert!(
            push(Notification::Event(herdr_protocol::hc::events::Event {
                seq: 12,
                kind: "turn".into(),
                terminal: Some("t2".into()),
                machine: None,
                data: json!({"turn": 5}),
            }))
            .is_empty()
        );

        // t2 enters done -> alerts done.
        assert_eq!(
            push(status_event(13, "t2", "done", "Claude", "Finished patch")),
            vec![CoreAlert {
                terminal: "t2".into(),
                created: 200,
                kind: "done",
                title: "Claude".into(),
                message: "Finished patch".into(),
            }]
        );

        // Repeat done report on t2 is ignored.
        assert!(push(status_event(14, "t2", "done", "Claude", "Finished patch")).is_empty());

        // Unattached pane t3 enters blocked -> alerts blocked.
        assert_eq!(
            push(status_event(15, "t3", "blocked", "Codex", "Needs approval")),
            vec![CoreAlert {
                terminal: "t3".into(),
                created: 300,
                kind: "blocked",
                title: "Codex".into(),
                message: "Needs approval".into(),
            }]
        );

        // Transitioning blocked -> error stays in the same attention state -> no re-alert.
        assert!(push(status_event(16, "t3", "error", "Codex", "Tool failed")).is_empty());

        // Leaving attention (working) then entering error alerts blocked (attention).
        assert!(push(status_event(17, "t3", "working", "Codex", "Retrying")).is_empty());
        assert_eq!(
            push(status_event(18, "t3", "error", "Codex", "Failed again")),
            vec![CoreAlert {
                terminal: "t3".into(),
                created: 300,
                kind: "blocked",
                title: "Codex".into(),
                message: "Failed again".into(),
            }]
        );

        // Recovery snapshot (Missed) resets baseline and emits no alert,
        // and suppresses subsequent repeat reports.
        let recovery_t2 = serde_json::from_value(terminal_json(
            "t2",
            200,
            Some(("blocked", "Claude", "Waiting")),
            true,
        ))
        .unwrap();
        assert!(
            push(Notification::Missed {
                seq: 25,
                terminals: vec![recovery_t2],
            })
            .is_empty()
        );
        assert!(push(status_event(26, "t2", "blocked", "Claude", "Still waiting")).is_empty());
        assert_eq!(
            push(status_event(27, "t2", "done", "Claude", "All done")).len(),
            1
        );
    }

    #[test]
    fn status_tracker_prunes_stale_pending_alerts_before_drain() {
        use herdr_protocol::hc::generated::SubscribeResult;

        let terminal_json = |addr: &str, created: u64, status: Option<(&str, &str, &str)>| {
            let status_val = status
                .map(|(state, title, msg)| json!({"state": state, "title": title, "msg": msg}));
            json!({
                "address": addr,
                "labels": {},
                "argv": ["claude"],
                "cwd": "/tmp",
                "state": "live",
                "created_ms": created,
                "screen": "exact",
                "cols": 80,
                "rows": 24,
                "reported": status.is_some(),
                "status": status_val
            })
        };

        let sub: SubscribeResult = serde_json::from_value(json!({
            "channel": 1,
            "seq": 1,
            "terminals": [
                terminal_json("t1", 100, Some(("working", "A", "run"))),
                terminal_json("t2", 200, Some(("working", "B", "run"))),
                terminal_json("t3", 300, Some(("working", "C", "run"))),
                terminal_json("t4", 400, Some(("working", "D", "run"))),
            ]
        }))
        .unwrap();

        let mut snapshot = Snapshot::new(sub).unwrap();
        let mut tracker = StatusTracker::from_snapshot(&snapshot);

        fn observe(snapshot: &mut Snapshot, tracker: &mut StatusTracker, notification: Notification) {
            let old = snapshot.seq();
            snapshot.apply(notification.clone()).unwrap();
            tracker.observe(&notification, snapshot, old);
        }

        let status_event = |seq: u64, addr: &str, state: &str| {
            Notification::Event(herdr_protocol::hc::events::Event {
                seq,
                kind: "status".into(),
                terminal: Some(addr.into()),
                machine: None,
                data: json!({
                    "reported": true,
                    "records": {},
                    "status": {"state": state, "title": addr, "msg": state}
                }),
            })
        };

        // Queue alerts for t1..t4 before draining.
        observe(&mut snapshot, &mut tracker, status_event(2, "t1", "done"));
        observe(&mut snapshot, &mut tracker, status_event(3, "t2", "done"));
        observe(&mut snapshot, &mut tracker, status_event(4, "t3", "blocked"));
        observe(&mut snapshot, &mut tracker, status_event(5, "t4", "done"));

        // t1 resumes working -> its pending alert is pruned.
        observe(&mut snapshot, &mut tracker, status_event(6, "t1", "working"));
        // t2 finishes -> its pending alert is pruned.
        observe(
            &mut snapshot,
            &mut tracker,
            Notification::Event(herdr_protocol::hc::events::Event {
                seq: 7,
                kind: "finished".into(),
                terminal: Some("t2".into()),
                machine: None,
                data: json!({
                    "reason": "exited",
                    "exit_code": 0,
                    "signal": null,
                    "finished_ms": 1000
                }),
            }),
        );
        // t3 restarts -> its pending alert is pruned.
        observe(
            &mut snapshot,
            &mut tracker,
            Notification::Event(herdr_protocol::hc::events::Event {
                seq: 8,
                kind: "restarted".into(),
                terminal: Some("t3".into()),
                machine: None,
                data: terminal_json("t3", 301, None),
            }),
        );

        // Only t4's alert remains.
        let remaining = tracker.drain();
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].terminal, "t4");

        // Queue a new alert on t1, then receive Missed -> pending alerts are cleared.
        observe(&mut snapshot, &mut tracker, status_event(9, "t1", "done"));
        assert!(tracker.has_pending());
        let recovery_t1 = serde_json::from_value(terminal_json("t1", 100, None)).unwrap();
        observe(
            &mut snapshot,
            &mut tracker,
            Notification::Missed {
                seq: 20,
                terminals: vec![recovery_t1],
            },
        );
        assert!(!tracker.has_pending());
        assert!(tracker.drain().is_empty());

        // Queue an alert on t1, then transition directly from done -> blocked before drain -> only latest remains.
        observe(&mut snapshot, &mut tracker, status_event(21, "t1", "done"));
        observe(&mut snapshot, &mut tracker, status_event(22, "t1", "blocked"));
        let replaced = tracker.drain();
        assert_eq!(replaced.len(), 1);
        assert_eq!(replaced[0].terminal, "t1");
        assert_eq!(replaced[0].kind, "blocked");

        // Queue an alert on t1, then remove it -> pending alert is pruned.
        observe(&mut snapshot, &mut tracker, status_event(23, "t1", "done"));
        assert!(tracker.has_pending());
        observe(
            &mut snapshot,
            &mut tracker,
            Notification::Event(herdr_protocol::hc::events::Event {
                seq: 24,
                kind: "removed".into(),
                terminal: Some("t1".into()),
                machine: None,
                data: json!({}),
            }),
        );
        assert!(tracker.drain().is_empty());
    }
}
