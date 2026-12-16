"""Shared test harness for lo-mcp-server live tests.

Launches an isolated headless LibreOffice that auto-boots the deployed MCP
extension (Jobs OnStartApp), waits for the HTTP health endpoint, exposes a
minimal MCP-over-HTTP client (stdlib only — no httpx), and tears the instance
down cleanly. Each instance gets a FRESH profile and its own port so several
can run side by side; JAVA_TOOL_OPTIONS carries per-instance -D overrides
(port, scripts dir, call timeout) because that is the only knob that reaches
the in-JVM BootJob (verified in M4).
"""
import json
import os
import secrets
import shutil
import subprocess
import tempfile
import time
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# Oxt under test: explicit LO_MCP_OXT, else the single lo-mcp-server-*.oxt the
# build produced (lets CI build a version-tagged oxt and test the same artifact).
OXT = os.environ.get("LO_MCP_OXT") or max(
    __import__("glob").glob(os.path.join(ROOT, "build", "libs", "lo-mcp-server-*.oxt")),
    default=os.path.join(ROOT, "build", "libs", "lo-mcp-server-0.1.0.oxt"))
SCRIPTS = os.path.join(ROOT, "scripts")
FIXTURE_SCRIPTS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fixture-scripts")

# The server generates its bearer token lazily on the first authenticated
# request, so a client cannot read one that does not exist yet. The harness
# therefore mints the token itself and pins the server's config dir there
# (lo.mcp.configDir): the server loads OUR token, and the client authenticates
# with the value it wrote. Deterministic — no user.home guessing, no first-boot
# race. One dir per port so concurrent instances don't share state.
def _cfg(port):
    return os.path.join(tempfile.gettempdir(), f"lo-mcp-cfg-{port}")


def _token_path(port):
    return os.path.join(_cfg(port), ".token")


def _write_token(port):
    cfg = _cfg(port)
    shutil.rmtree(cfg, ignore_errors=True)
    os.makedirs(cfg, exist_ok=True)
    tok = secrets.token_hex(16)
    with open(_token_path(port), "w") as f:
        f.write(tok + "\n")
    return tok


def token(port):
    with open(_token_path(port)) as f:
        return f.read().strip()


def _sudo_prefix():
    """Empty for root, ['sudo','-n'] otherwise (CI runners are non-root with
    passwordless sudo). LO_MCP_SUDO=0 forces none."""
    if os.environ.get("LO_MCP_SUDO") == "0" or os.geteuid() == 0:
        return []
    return ["sudo", "-n"]

def deploy_oxt():
    """Install the .oxt into the shared context so every profile auto-boots it.
    Must run with no LIVE soffice (a concurrent instance stages a bad copy).
    Idempotent: re-running replaces the existing install."""
    _kill_all_soffice()
    if not os.path.isfile(OXT):
        raise RuntimeError(f"missing {OXT} — run ./build.sh first")
    # The shared extension cache is root-owned; non-root runners (CI) need sudo.
    sudo = _sudo_prefix()
    subprocess.run(sudo + ["unopkg", "remove", "--shared", "com.haarer.lo.mcpserver"],
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    # shared cache leaves permanent .tmp_ dirs; clear stale staging so the
    # scripts-dir glob (deploy-scripts.sh / this harness) can't pick a stale copy.
    subprocess.run(" ".join(sudo) + " find /usr/lib/libreoffice/share/uno_packages -name '*.tmp_' -type d -exec rm -rf {} +",
                   shell=True, stderr=subprocess.DEVNULL)
    subprocess.run(sudo + ["unopkg", "add", "--shared", "-f", OXT],
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    # unopkg add's stdout is unreliable (empty when already present); confirm via
    # the registry listing instead.
    lst = subprocess.run(["unopkg", "list", "--shared"],
                         stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    if "com.haarer.lo.mcpserver" not in (lst.stdout or ""):
        raise RuntimeError("extension not present after unopkg add:\n" + (lst.stdout or ""))


class McpClient:
    """Minimal MCP-over-streamable-HTTP client (Bearer auth, one session id)."""

    def __init__(self, port):
        self.port = port
        self.url = f"http://127.0.0.1:{port}/mcp"
        self.sid = None
        self._id = 0

    def _req(self, method, params, auth=True, sid=True, timeout=30):
        self._id += 1
        body = json.dumps({"jsonrpc": "2.0", "id": self._id,
                           "method": method, "params": params}).encode()
        h = {"Content-Type": "application/json"}
        if auth:
            h["Authorization"] = "Bearer " + token(self.port)
        if sid and self.sid:
            h["Mcp-Session-Id"] = self.sid
        req = urllib.request.Request(self.url, data=body, headers=h)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                if self.sid is None:
                    s = r.headers.get("Mcp-Session-Id")
                    if s:
                        self.sid = s
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, None

    def initialize(self):
        status, _ = self._req("initialize", {})
        return status == 200 and self.sid is not None

    def tool(self, name, arguments, timeout=30):
        """Call a tool; return (is_error, parsed_text_json_or_raw)."""
        status, resp = self._req("tools/call", {"name": name, "arguments": arguments},
                                 timeout=timeout)
        if resp is None:
            return True, {"error": f"http {status}"}
        if "error" in resp:
            return True, {"error": resp["error"]}
        res = resp["result"]
        text = res["content"][0]["text"]
        try:
            parsed = json.loads(text)
        except Exception:
            parsed = {"raw": text}
        return bool(res.get("isError")), parsed

    def call(self, name, arguments, timeout=30):
        """Tool call returning just the parsed payload (error becomes a dict with 'error')."""
        is_err, parsed = self.tool(name, arguments, timeout=timeout)
        if is_err and "error" not in parsed:
            parsed = {"error": parsed.get("raw", str(parsed))}
        return parsed

    def list_tools(self):
        _, resp = self._req("tools/list", {})
        return resp["result"]["tools"] if resp and "result" in resp else []

    def read_resource(self, uri):
        _, resp = self._req("resources/read", {"uri": uri})
        return resp

    def unauth(self, method="tools/list", params=None):
        """POST without the Bearer header; returns the HTTP status code."""
        status, _ = self._req(method, params or {}, auth=False, sid=False)
        return status


def _kill_all_soffice():
    subprocess.run(["pkill", "-9", "-x", "soffice.bin"], stderr=subprocess.DEVNULL)
    subprocess.run(["pkill", "-9", "-f", "soffice.bin"], stderr=subprocess.DEVNULL)
    time.sleep(1)


def launch_lo(port, profile, scripts=None, props=None, health_timeout=120):
    """Start an isolated headless LO that boots the extension; return the Popen.

    profile: absolute path to a FRESH UserInstallation dir (created here).
    scripts: -Dlo.mcp.scripts override (absolute).
    props:   extra -D system properties (e.g. lo.mcp.call.timeout.ms).
    """
    shutil.rmtree(profile, ignore_errors=True)
    os.makedirs(profile, exist_ok=True)
    lock = os.path.join(profile, ".lock")
    if os.path.exists(lock):
        os.remove(lock)

    # Mint the bearer token and pin the server's config dir to it BEFORE launch,
    # so the server loads our token instead of generating one lazily on first
    # auth (the harness client would otherwise read a file that never exists —
    # the first-boot bug that failed CI on a clean runner).
    _write_token(port)
    system_props = {"lo.mcp.port": str(port), "lo.mcp.configDir": _cfg(port)}
    if scripts:
        system_props["lo.mcp.scripts"] = scripts
    if props:
        system_props.update({k: str(v) for k, v in props.items()})
    opts = " ".join(f"-D{k}={v}" for k, v in system_props.items())

    env = os.environ.copy()
    if opts:
        env["JAVA_TOOL_OPTIONS"] = opts

    proc = subprocess.Popen(
        ["soffice", "--headless", "--norestore", "--nofirststartwizard",
         f"-env:UserInstallation=file://{profile}"],
        env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    _wait_health(port, health_timeout)
    return proc


def _wait_health(port, timeout):
    url = f"http://127.0.0.1:{port}/health"
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=2) as r:
                if r.status == 200:
                    return
        except Exception:
            pass
        time.sleep(1)
    raise RuntimeError(f"soffice did not become healthy on :{port} within {timeout}s")


def stop_lo(proc, profile):
    """Terminate the LO instance(s) for THIS profile only, then clear its lock."""
    try:
        subprocess.run(["pkill", "-f", f"UserInstallation=file://{profile}"],
                       stderr=subprocess.DEVNULL)
        time.sleep(1)
        subprocess.run(["pkill", "-9", "-f", f"UserInstallation=file://{profile}"],
                       stderr=subprocess.DEVNULL)
    except Exception:
        pass
    try:
        if proc and proc.poll() is None:
            proc.wait(timeout=5)
    except Exception:
        pass
    lock = os.path.join(profile, ".lock")
    if os.path.exists(lock):
        try:
            os.remove(lock)
        except OSError:
            pass
