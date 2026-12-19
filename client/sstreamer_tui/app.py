"""sstreamer-tui: pick a session on the server and read its transcript live (read-only)."""
from __future__ import annotations

import argparse
import os
import re
import sys
import time
from pathlib import Path

from rich.text import Text
from textual import on
from textual.app import App, ComposeResult
from textual.binding import Binding
from textual.containers import Vertical, VerticalScroll
from textual.screen import Screen
from textual.widgets import Button, DataTable, Footer, Input, Label, Static

from .api import Api, ApiError

if sys.version_info >= (3, 11):
    import tomllib
else:  # pragma: no cover
    import tomli as tomllib

CONFIG_PATH = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "sstreamer-tui.toml"
MODEL_STYLE = {"parakeet": "bold cyan", "whisper": "bold magenta"}


# ------------------------------------------------------------------ config
def load_config() -> dict:
    try:
        return tomllib.loads(CONFIG_PATH.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def save_config(url: str, token: str) -> None:
    """Remember the connection; the file holds the token, so it is private (mode 600)."""
    CONFIG_PATH.parent.mkdir(parents=True, exist_ok=True)
    fd = os.open(CONFIG_PATH, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(f'url = "{url}"\ntoken = "{token}"\n')


# ------------------------------------------------------------------ formatting
def fmt_duration(sec: float | None) -> str:
    if sec is None:
        return "-"
    t = int(sec)
    return f"{t // 3600}:{t // 60 % 60:02d}:{t % 60:02d}" if t >= 3600 else f"{t // 60}:{t % 60:02d}"


def fmt_started(ts: int) -> str:
    return time.strftime("%d %b %H:%M", time.localtime(ts)) if ts else "-"


def model_label(m: str) -> str:
    return {"parakeet": "Parakeet", "whisper": "Whisper"}.get(m, m)


# ------------------------------------------------------------------ connect screen
class ConnectScreen(Screen[tuple[str, str] | None]):
    BINDINGS = [Binding("escape", "cancel", "Cancel")]

    CSS = """
    ConnectScreen { align: center middle; }
    #box { width: 64; height: auto; border: round $primary; padding: 1 2; }
    #box Input { margin-bottom: 1; }
    #err { color: $error; height: auto; }
    """

    def __init__(self, url: str = "", token: str = "", error: str = ""):
        super().__init__()
        self._url, self._token, self._error = url, token, error

    def compose(self) -> ComposeResult:
        with Vertical(id="box"):
            yield Label("Connect to your sstreamer server")
            yield Input(self._url, placeholder="http://your-server:8080", id="url")
            yield Input(self._token, placeholder="access token", password=True, id="token")
            yield Static(self._error, id="err")
            yield Button("Connect", variant="primary", id="go")

    def on_mount(self) -> None:
        self.query_one("#token" if self._url else "#url", Input).focus()

    @on(Input.Submitted)
    @on(Button.Pressed, "#go")
    def submit(self) -> None:
        url = self.query_one("#url", Input).value.strip()
        token = self.query_one("#token", Input).value.strip()
        if not url or not token:
            self.query_one("#err", Static).update("Both the address and the token are needed")
            return
        self.dismiss((url, token))

    def action_cancel(self) -> None:
        self.dismiss(None)


# ------------------------------------------------------------------ session list
class SessionsScreen(Screen):
    BINDINGS = [
        Binding("r", "refresh", "Refresh"),
        Binding("c", "connection", "Server"),
        Binding("q", "app.quit", "Quit"),
    ]

    CSS = """
    #status { height: 1; padding: 0 1; color: $text-muted; }
    DataTable { height: 1fr; }
    """

    def compose(self) -> ComposeResult:
        yield Static("sstreamer - sessions on the server (Enter opens one)", id="status")
        yield DataTable(cursor_type="row", zebra_stripes=True, id="table")
        yield Footer()

    def on_mount(self) -> None:
        t = self.query_one(DataTable)
        t.add_column("", key="live", width=2)
        t.add_column("Device", key="name", width=22)
        t.add_column("Started", key="started", width=13)
        t.add_column("Length", key="len", width=8)
        t.add_column("Models", key="models", width=18)
        t.add_column("Chunks", key="chunks", width=6)
        t.add_column("Text", key="text", width=80)
        t.focus()
        self.set_interval(3, self.action_refresh)
        self.call_after_refresh(self.action_refresh)

    async def action_refresh(self) -> None:
        app: SstreamerApp = self.app  # type: ignore[assignment]
        status = self.query_one("#status", Static)
        try:
            rows = await app.api.sessions()
        except ApiError as e:
            status.update(Text(f"{e}   (r: retry, c: change server)", style="red"))
            return
        app.remember_connection()
        # live sessions first, then newest first
        rows.sort(key=lambda s: (not s.get("live"), -s.get("started_ts", 0)))
        t = self.query_one(DataTable)
        keep = self._current_key()
        t.clear()
        for s in rows:
            t.add_row(
                Text("●", style="bold red") if s.get("live") else "",
                s.get("name") or "(unnamed)",
                fmt_started(s.get("started_ts", 0)),
                fmt_duration(s.get("duration")),
                " + ".join(model_label(m) for m in s.get("models", [])) or "-",
                str(s.get("chunks", 0)),
                (s.get("preview") or "").replace("\n", " ")[:80],
                key=s["id"],
            )
        if keep is not None:
            try:
                t.move_cursor(row=t.get_row_index(keep))
            except Exception:  # the session is gone
                pass
        live = sum(1 for s in rows if s.get("live"))
        status.update(f"{len(rows)} sessions, {live} live - Enter opens one, r refreshes, c changes the server")

    def _current_key(self) -> str | None:
        t = self.query_one(DataTable)
        if t.row_count == 0:
            return None
        try:
            return t.coordinate_to_cell_key(t.cursor_coordinate).row_key.value
        except Exception:
            return None

    @on(DataTable.RowSelected)
    def open_session(self, event: DataTable.RowSelected) -> None:
        sid = event.row_key.value
        if sid:
            self.app.push_screen(WatchScreen(sid))

    def action_connection(self) -> None:
        app: SstreamerApp = self.app  # type: ignore[assignment]
        app.push_screen(ConnectScreen(app.api.base, app.api.token), app.reconnect)


# ------------------------------------------------------------------ watching one session
class Chunk:
    """One utterance and what each model said about it."""

    def __init__(self, seg: int, start: float | None, end: float | None):
        self.seg, self.start, self.end = seg, start, end
        self.texts: dict[str, str] = {}
        self.took: dict[str, float] = {}
        self.models: list[str] = []
        self.widget = Static(classes="chunk")


class WatchScreen(Screen):
    BINDINGS = [
        Binding("escape,b", "back", "Back"),
        Binding("c", "copy", "Copy text"),
        Binding("s", "save", "Save .txt"),
        Binding("f", "follow", "Follow"),
        Binding("r", "reconnect", "Reconnect"),
        Binding("q", "app.quit", "Quit"),
    ]

    CSS = """
    #head { height: auto; padding: 0 1; background: $boost; }
    #log { height: 1fr; padding: 0 1; }
    .chunk { margin-top: 1; height: auto; }
    #partial { height: auto; padding: 0 1; color: $text-muted; text-style: italic; }
    """

    def __init__(self, sid: str):
        super().__init__()
        self.sid = sid
        self.chunks: dict[int, Chunk] = {}
        self.device = ""
        self.started_ts = 0
        self.expected: list[str] = []
        self.live = False
        self.ended = False
        self.follow = True
        self.error = ""

    def compose(self) -> ComposeResult:
        yield Static("connecting...", id="head")
        yield VerticalScroll(id="log")
        yield Static("", id="partial")
        yield Footer()

    def on_mount(self) -> None:
        self.start_stream()

    # ---- stream -------------------------------------------------------
    def start_stream(self) -> None:
        self.run_worker(self._stream(), exclusive=True, group="stream")

    async def _stream(self) -> None:
        app: SstreamerApp = self.app  # type: ignore[assignment]
        self.error, self.ended = "", False
        await self.query_one("#log", VerticalScroll).remove_children()
        self.chunks.clear()
        self.query_one("#partial", Static).update("")
        try:
            async for msg in app.api.watch(self.sid):
                self.handle(msg)
        except ApiError as e:
            self.error = str(e)
        self.ended = True
        self.query_one("#partial", Static).update("")
        for c in self.chunks.values():  # nothing more will arrive: stop showing "transcribing"
            self.render_chunk(c)
        self.drop_empty()
        self.render_head()

    def handle(self, msg: dict) -> None:
        kind = msg.get("type")
        if kind == "hello":
            self.device = msg.get("name") or ""
            self.started_ts = msg.get("started_ts") or 0
            self.expected = msg.get("models") or []
            self.live = bool(msg.get("live"))
            self.render_head()
        elif kind == "segment":
            self.chunk(msg["seg"], msg.get("start"), msg.get("end"))
        elif kind == "partial":
            self.query_one("#partial", Static).update(
                Text(f"{model_label(msg.get('model', ''))}: {msg.get('text', '')}", style="italic dim")
            )
        elif kind == "final":
            c = self.chunk(msg["seg"], msg.get("start"), msg.get("end"))
            m = msg.get("model", "asr")
            c.texts[m] = (msg.get("text") or "").strip()
            if "took" in msg:
                c.took[m] = msg["took"]
            if c.texts[m]:
                self.query_one("#partial", Static).update("")
            self.render_chunk(c)
            self.drop_empty()
            self.render_head()
        elif kind == "done":
            self.live = False

    def chunk(self, seg: int, start: float | None, end: float | None) -> Chunk:
        c = self.chunks.get(seg)
        if c is None:
            c = Chunk(seg, start, end)
            self.chunks[seg] = c
            log = self.query_one("#log", VerticalScroll)
            log.mount(c.widget)
            self.render_chunk(c)
        return c

    def drop_empty(self) -> None:
        """A chunk where every model answered with nothing is not worth a card (same as the app)."""
        for seg, c in list(self.chunks.items()):
            answered = set(c.texts)
            if answered >= set(self.expected or answered) and not any(c.texts.values()) and answered:
                c.widget.remove()
                del self.chunks[seg]

    # ---- rendering ----------------------------------------------------
    def render_chunk(self, c: Chunk) -> None:
        t = Text()
        when = time.strftime("%H:%M:%S", time.localtime(self.started_ts + (c.start or 0))) if self.started_ts else ""
        length = f" - {c.end - c.start:.1f} s" if c.start is not None and c.end is not None else ""
        t.append(f"{when}{length}", style="dim")
        models = [m for m in (self.expected or list(c.texts)) if m in c.texts or self.live and not self.ended]
        multi = len(self.expected) > 1 or len(c.texts) > 1
        for m in models or list(c.texts):
            t.append("\n")
            if multi:
                t.append(f"{model_label(m)} ", style=MODEL_STYLE.get(m, "bold"))
            if m in c.texts:
                t.append(c.texts[m] or "(no speech recognised)", style="" if c.texts[m] else "dim")
                if multi and m in c.took:
                    t.append(f"  {c.took[m]:.1f} s", style="dim")
            else:
                t.append("transcribing...", style="italic dim")
        c.widget.update(t)
        if self.follow:
            self.query_one("#log", VerticalScroll).scroll_end(animate=False)

    def render_head(self) -> None:
        if self.error:
            state = Text(f"  {self.error}  (r: reconnect)", style="bold red")
        elif self.live and not self.ended:
            state = Text("  ● LIVE", style="bold red")
        else:
            state = Text("  ended", style="dim")
        head = Text(self.device or "(unnamed)", style="bold")
        head.append(f"  {fmt_started(self.started_ts)}  {' + '.join(model_label(m) for m in self.expected)}  "
                    f"{len(self.chunks)} chunks")
        head.append_text(state)
        head.append(f"   follow: {'on' if self.follow else 'off'}", style="dim")
        self.query_one("#head", Static).update(head)

    # ---- actions ------------------------------------------------------
    def export_text(self) -> str:
        out = []
        for c in sorted(self.chunks.values(), key=lambda c: c.seg):
            rows = [(m, c.texts[m]) for m in (self.expected or list(c.texts)) if c.texts.get(m)]
            if len(self.expected) > 1:
                out.append("\n".join(f"[{model_label(m)}] {t}" for m, t in rows))
            else:
                out.append("\n".join(t for _, t in rows))
        return "\n\n".join(x for x in out if x)

    def action_back(self) -> None:
        self.workers.cancel_group(self, "stream")
        self.app.pop_screen()

    def action_copy(self) -> None:
        text = self.export_text()
        if not text:
            self.notify("Nothing to copy yet", severity="warning")
            return
        self.app.copy_to_clipboard(text)
        self.notify(f"Copied {len(text)} characters")

    def action_save(self) -> None:
        text = self.export_text()
        if not text:
            self.notify("Nothing to save yet", severity="warning")
            return
        slug = re.sub(r"[^A-Za-z0-9_-]+", "_", self.device).strip("_") or "session"
        path = Path.cwd() / f"sstreamer_{slug}_{time.strftime('%Y%m%d_%H%M%S', time.localtime(self.started_ts or time.time()))}.txt"
        path.write_text(text + "\n", encoding="utf-8")
        self.notify(f"Saved {path}")

    def action_follow(self) -> None:
        self.follow = not self.follow
        if self.follow:
            self.query_one("#log", VerticalScroll).scroll_end(animate=False)
        self.render_head()

    def action_reconnect(self) -> None:
        self.start_stream()


# ------------------------------------------------------------------ app
class SstreamerApp(App):
    TITLE = "sstreamer"

    def __init__(self, url: str = "", token: str = "", save: bool = False):
        super().__init__()
        self.api = Api(url, token)
        self._unsaved = save  # connection came from the command line / prompt: remember it after it works

    def on_mount(self) -> None:
        if self.api.base and self.api.token:
            self.push_screen(SessionsScreen())
        else:
            self.push_screen(ConnectScreen(self.api.base, self.api.token), self.reconnect)

    def reconnect(self, result: tuple[str, str] | None) -> None:
        if result is None:
            if not (self.api.base and self.api.token):
                self.exit()
            return
        old = self.api
        self.api = Api(*result)
        self._unsaved = True
        self.run_worker(old.close())
        if isinstance(self.screen, SessionsScreen):
            self.run_worker(self.screen.action_refresh())
        else:
            self.push_screen(SessionsScreen())

    def remember_connection(self) -> None:
        if self._unsaved:
            self._unsaved = False
            try:
                save_config(self.api.base, self.api.token)
            except OSError:
                pass

    async def on_unmount(self) -> None:
        await self.api.close()


def main() -> None:
    ap = argparse.ArgumentParser(prog="sstreamer-tui", description="Watch a sstreamer session from the terminal (read-only).")
    ap.add_argument("url", nargs="?", help="server address, e.g. http://your-server:8080")
    ap.add_argument("--token", help="access token (or set SSTREAMER_TOKEN)")
    a = ap.parse_args()
    cfg = load_config()
    url = a.url or os.environ.get("SSTREAMER_URL") or cfg.get("url", "")
    token = a.token or os.environ.get("SSTREAMER_TOKEN") or cfg.get("token", "")
    explicit = bool((a.url or a.token or os.environ.get("SSTREAMER_URL") or os.environ.get("SSTREAMER_TOKEN"))
                    and (url != cfg.get("url") or token != cfg.get("token")))
    SstreamerApp(url, token, save=explicit).run()


if __name__ == "__main__":
    main()
