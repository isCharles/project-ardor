"""Loopback OpenAI-compatible adapter for deployment-configured Ardor routes."""
import hmac
import http.client
import json
import os
import queue
import re
import select
import signal
import socket
import subprocess
import tempfile
import threading
import time
import tomllib
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

MODELS = ("workbuddy", "codex", "qoder")
FREE_MODEL = "hy4flash-free"
WORKBUDDY_MODEL_ID = "cn/" + FREE_MODEL
LIMIT = 512 * 1024


class Failure(Exception):
    def __init__(self, code, status=502):
        self.code = code
        self.status = status


def setting(name):
    value = os.environ.get("ARDOR_BRIDGE_" + name)
    if not value:
        raise Failure("route_not_configured", 503)
    return value


def workbuddy_endpoint(key="WORKBUDDY_KEY"):
    url = urlsplit(setting("WORKBUDDY_URL"))
    if (url.scheme != "http" or url.hostname != "127.0.0.1" or not url.port
            or url.path != "/v1" or url.username or url.query or url.fragment):
        raise Failure("invalid_workbuddy_url", 503)
    headers = {"Authorization": "Bearer " + setting(key),
               "Content-Type": "application/json"}
    return url, headers


def workbuddy_paid_enabled():
    return (os.environ.get("ARDOR_BRIDGE_WORKBUDDY_ALLOW_PAID", "").strip().lower() == "true"
            and bool(os.environ.get("ARDOR_BRIDGE_WORKBUDDY_PAID_KEY", "").strip()))


def workbuddy(messages, output_format, _alive, model=WORKBUDDY_MODEL_ID):
    if model != WORKBUDDY_MODEL_ID and not workbuddy_paid_enabled():
        raise Failure("workbuddy_paid_model_not_enabled", 403)
    key = "WORKBUDDY_KEY" if model == WORKBUDDY_MODEL_ID else "WORKBUDDY_PAID_KEY"
    url, headers = workbuddy_endpoint(key)
    body = {"model": model, "messages": messages, "stream": False}
    if output_format:
        body["response_format"] = {"type": "json_object"}
    connection = http.client.HTTPConnection(url.hostname, url.port, timeout=90)
    try:
        connection.request("POST", "/v1/chat/completions", json.dumps(body), headers)
        reply = connection.getresponse()
        if reply.status == 429:
            raise Failure("workbuddy_rate_limited", 429)
        if reply.status in (401, 403):
            raise Failure("workbuddy_auth_required", 503)
        if reply.status != 200:
            raise Failure("workbuddy_upstream_failed", 503 if reply.status >= 500 else 502)
        data = decode(reply.read(LIMIT + 1))
    finally:
        connection.close()
    if data.get("model") != model:
        raise Failure("unexpected_workbuddy_model")
    try:
        choice = data["choices"][0]
        if choice.get("finish_reason") != "stop":
            raise Failure("incomplete_workbuddy_response")
        return choice["message"]["content"], model.removeprefix("cn/"), data.get("usage")
    except (KeyError, IndexError, TypeError) as exc:
        raise Failure("invalid_workbuddy_response") from exc


def decode(raw):
    try:
        data = json.loads(raw)
        if isinstance(data, dict):
            return data
    except (ValueError, UnicodeError):
        pass
    raise Failure("invalid_json")


def usage(raw, input_key, output_key):
    if not isinstance(raw, dict):
        return None
    a, b = raw.get(input_key), raw.get(output_key)
    if any(type(n) is not int or n < 0 for n in (a, b)) or a + b == 0:
        return None
    return {"prompt_tokens": a, "completion_tokens": b, "total_tokens": a + b}


def private_env():
    names = ("SYSTEMROOT", "WINDIR", "PATH", "USERPROFILE", "HOME",
             "LOCALAPPDATA", "APPDATA", "TEMP", "TMP", "LANG")
    return {name: os.environ[name] for name in names if name in os.environ}


def spawn(argv, cwd, env, *, capture_stderr=False):
    try:
        return subprocess.Popen(argv, cwd=cwd, env=env, stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE if capture_stderr else subprocess.DEVNULL,
                                encoding="utf-8", errors="strict",
                                start_new_session=os.name != "nt",
                                creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
    except OSError as exc:
        raise Failure("cli_start_failed", 503) from exc


def stop(proc):
    if proc.poll() is None:
        if os.name == "nt":
            subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                           capture_output=True, timeout=5, check=False,
                           creationflags=subprocess.CREATE_NO_WINDOW)
        else:
            os.killpg(proc.pid, signal.SIGKILL)
        if proc.poll() is None:
            proc.kill()
    proc.wait(timeout=5)
    for handle in (proc.stdin, proc.stdout, proc.stderr):
        if handle:
            handle.close()


def check(deadline, alive):
    if not alive():
        raise Failure("client_disconnected", 499)
    if time.monotonic() >= deadline:
        raise Failure("model_timeout", 504)


def instructions(messages, output_format):
    transcript = json.dumps(messages, ensure_ascii=False)
    suffix = " Return one JSON object without Markdown." if output_format else ""
    return ("Respond to this chat transcript according to its message roles. "
            "Answer in text. Do not use tools, access files, or browse." + suffix + "\n" + transcript)


class Rpc:
    def __init__(self, proc, alive):
        self.proc = proc
        self.alive = alive
        self.deadline = time.monotonic() + 95
        self.messages = queue.Queue(maxsize=256)
        self.ident = 0
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        try:
            for line in self.proc.stdout:
                self.messages.put(decode(line), timeout=1)
        except (Failure, OSError, UnicodeError, ValueError, queue.Full):
            pass

    def send(self, method, params, ident=None):
        data = {"method": method, "params": params}
        if ident is not None:
            data["id"] = ident
        try:
            self.proc.stdin.write(json.dumps(data) + "\n")
            self.proc.stdin.flush()
        except OSError as exc:
            raise Failure("cli_exited") from exc

    def next(self):
        while True:
            check(self.deadline, self.alive)
            try:
                return self.messages.get(timeout=0.15)
            except queue.Empty:
                if self.proc.poll() is not None:
                    raise Failure("cli_exited")

    def call(self, method, params):
        self.ident += 1
        self.send(method, params, self.ident)
        deferred = []
        while True:
            event = self.next()
            if event.get("id") == self.ident and "method" not in event:
                self.pending = deferred
                if "error" in event:
                    raise Failure("codex_rpc_failed")
                return event.get("result", {})
            if "id" in event and "method" in event:
                raise Failure("unexpected_codex_tool")
            deferred.append(event)


def codex_environment():
    env = private_env()
    home = Path(setting("CODEX_HOME")).resolve()
    if home == (Path.home() / ".codex").resolve() or not home.is_dir():
        raise Failure("dedicated_codex_home_required", 503)
    config = home / "config.toml"
    if config.exists() and tomllib.loads(config.read_text(encoding="utf-8")):
        raise Failure("codex_home_config_must_be_empty", 503)
    env["CODEX_HOME"] = str(home)
    return env


def spawn_codex(cwd):
    return spawn([setting("CODEX_EXE"), "app-server", "-c", 'sandbox_mode="read-only"',
                      "-c", 'approval_policy="never"', "-c", 'web_search="disabled"',
                      "-c", "features.shell_tool=false", "-c", "features.skip_host_skill_discovery=true",
                      "-c", "features.omit_skill_descriptions=true"], cwd, codex_environment())


def codex_source_usage(alive):
    with tempfile.TemporaryDirectory(prefix="ardor-codex-usage-") as cwd:
        proc = spawn_codex(cwd)
        rpc = Rpc(proc, alive)
        rpc.deadline = time.monotonic() + 12
        try:
            rpc.call("initialize", {"clientInfo": {"name": "ardor_model_bridge", "version": "1"},
                                    "capabilities": {"experimentalApi": True}})
            rpc.send("initialized", {})
            if not rpc.call("account/read", {}).get("account"):
                raise Failure("codex_login_required", 503)
            raw = rpc.call("account/rateLimits/read", {}).get("rateLimits") or {}
            windows = []
            for slot in ("primary", "secondary"):
                window = raw.get(slot)
                if not isinstance(window, dict):
                    continue
                used = window.get("usedPercent")
                duration = window.get("windowDurationMins")
                resets = window.get("resetsAt")
                if (type(used) not in (int, float) or not 0 <= used <= 100
                        or type(duration) is not int or duration < 1):
                    continue
                windows.append({"remainingPercent": round(100 - used, 2), "windowMinutes": duration,
                                "resetsAt": resets if type(resets) is int else None})
            return {"source": "codex", "windows": windows, "observedAt": int(time.time())}
        finally:
            stop(proc)


def codex(messages, output_format, alive, model=None):
    model = model or setting("CODEX_MODEL")
    with tempfile.TemporaryDirectory(prefix="ardor-codex-") as cwd:
        proc = spawn_codex(cwd)
        rpc = Rpc(proc, alive)
        thread_id = turn_id = None
        finished_turn = False
        try:
            rpc.call("initialize", {"clientInfo": {"name": "ardor_model_bridge", "version": "1"},
                                    "capabilities": {"experimentalApi": True}})
            rpc.send("initialized", {})
            account = rpc.call("account/read", {})
            if not account.get("account"):
                raise Failure("codex_login_required", 503)
            thread = rpc.call("thread/start", {"model": model, "cwd": cwd, "ephemeral": True,
                                              "sandbox": "read-only", "approvalPolicy": "never",
                                              "dynamicTools": []})
            sandbox = thread.get("sandbox", {})
            if sandbox.get("type") != "readOnly" or sandbox.get("networkAccess", False):
                raise Failure("codex_sandbox_unverified", 503)
            if thread.get("model") != model:
                raise Failure("unexpected_codex_model")
            thread_id = thread["thread"]["id"]
            turn = rpc.call("turn/start", {"threadId": thread_id, "input": [
                {"type": "text", "text": instructions(messages, output_format), "text_elements": []}]})
            turn_id = turn["turn"]["id"]
            pending = iter(rpc.pending)
            parts = []
            tokens = None
            while True:
                event = next(pending, None) or rpc.next()
                method, params = event.get("method"), event.get("params", {})
                if "id" in event:
                    raise Failure("unexpected_codex_tool")
                if method in ("item/started", "item/completed"):
                    item = params.get("item", {})
                    if item.get("type") not in ("userMessage", "agentMessage", "reasoning", "plan"):
                        raise Failure("unexpected_codex_tool")
                    if method == "item/completed" and item.get("type") == "agentMessage":
                        parts.append(item.get("text", ""))
                elif method == "thread/tokenUsage/updated":
                    tokens = usage(params.get("tokenUsage", {}).get("last"), "inputTokens", "outputTokens")
                elif method == "turn/completed":
                    finished = params.get("turn", {})
                    if finished.get("id") != turn_id:
                        continue
                    finished_turn = True
                    if finished.get("status") != "completed":
                        raise Failure("codex_turn_failed")
                    return "\n".join(parts), thread.get("model", model), tokens
        finally:
            if thread_id and turn_id and not finished_turn and proc.poll() is None:
                try:
                    rpc.send("turn/interrupt", {"threadId": thread_id, "turnId": turn_id}, rpc.ident + 1)
                except Failure:
                    pass
            stop(proc)


def qoder_container(docker, name, image=None):
    network = setting("QODER_DOCKER_NETWORK")
    volume = setting("QODER_DOCKER_AUTH_VOLUME")
    if any(not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*", item) for item in (network, volume)):
        raise Failure("invalid_qoder_container_settings", 503)
    proxy = urlsplit(setting("QODER_DOCKER_PROXY"))
    if (proxy.scheme != "http" or not proxy.hostname or not proxy.port or proxy.username is not None
            or proxy.path or proxy.query or proxy.fragment):
        raise Failure("invalid_qoder_container_settings", 503)
    try:
        result = subprocess.run([docker, "network", "inspect", "--format", "{{.Internal}}", network],
                                env=private_env(), timeout=5, capture_output=True, text=True, check=False)
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise Failure("qoder_network_unverified", 503) from exc
    if result.returncode or result.stdout.strip() != "true":
        raise Failure("qoder_network_unverified", 503)
    return [
        docker, "run", "--rm", "-i", "--pull", "never", "--name", name,
        "--network", network,
        "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
        "--user", "10001:10001", "--pids-limit", "64", "--workdir", "/workspace",
        "--tmpfs", "/tmp:rw,noexec,nosuid,nodev,size=32m",
        "--mount", f"type=volume,source={volume},target=/qoder-auth",
        "--env", "HOME=/tmp", "--env", "QODERCN_CONFIG_DIR=/qoder-auth",
        "--env", "HTTPS_PROXY=" + setting("QODER_DOCKER_PROXY"),
        "--env", "HTTP_PROXY=" + setting("QODER_DOCKER_PROXY"),
        image or setting("QODER_DOCKER_IMAGE"),
    ]


def qoder(messages, output_format, alive, model=None):
    # The deployment launcher must provide a separately authorized, restricted Qoder identity.
    # It owns the OS isolation and passes these arguments to the pinned Qoder CLI.
    docker = os.environ.get("ARDOR_BRIDGE_QODER_DOCKER_EXE")
    launcher = docker or setting("QODER_ISOLATED_EXE")
    model = model or setting("QODER_MODEL")
    name = "ardor-qoder-request-" + uuid.uuid4().hex
    container = qoder_container(docker, name) if docker else None
    with tempfile.TemporaryDirectory(prefix="ardor-qoder-") as cwd:
        with tempfile.TemporaryDirectory(prefix="ardor-qoder-config-") as cfg_dir:
            empty = Path(cfg_dir) / "mcp.json"
            empty.write_text('{"mcpServers":{}}', encoding="utf-8")
            mcp_config = '{"mcpServers":{}}' if container else str(empty)
            proc = spawn((container or [launcher]) + [
                "-p", "--input-format", "text", "--output-format", "json",
                "-m", model, "--tools", "", "--max-turns", "2",
                "--mcp-config", mcp_config, "--strict-mcp-config", "--no-session-persistence",
                "--disallowed-tools", "mcp_list,mcp_get,mcp_call", "-w", "/workspace" if container else cwd,
            ], cwd, private_env(), capture_stderr=True)
            deadline = time.monotonic() + 95
            try:
                first = True
                while True:
                    check(deadline, alive)
                    try:
                        out, error_output = proc.communicate(instructions(messages, output_format) if first else None,
                                                  timeout=0.2)
                        break
                    except subprocess.TimeoutExpired:
                        first = False
                if proc.returncode:
                    diagnostic = (out + "\n" + error_output).lower()
                    if any(marker in diagnostic for marker in (
                            "not logged in", "please login", "please log in", "please sign in",
                            "not authenticated", "请登录", "请先登录")):
                        raise Failure("qoder_auth_required", 503)
                data = decode(out)
                if proc.returncode or data.get("is_error"):
                    error = str(data.get("result", "")).lower()
                    if any(s in error for s in ("quota", "rate limit", "credit", "429")):
                        raise Failure("qoder_rate_limited", 429)
                    raise Failure("qoder_cli_failed")
                return data.get("result"), model, usage(data.get("usage"), "input_tokens", "output_tokens")
            finally:
                stop(proc)
                if docker:
                    try:
                        subprocess.run([docker, "rm", "-f", name], env=private_env(), timeout=10,
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
                    except (OSError, subprocess.TimeoutExpired) as exc:
                        raise Failure("qoder_container_cleanup_failed") from exc


MODEL_SUFFIX = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}")


def credit_multiplier(value):
    if isinstance(value, bool) or not isinstance(value, (int, float, str)):
        return None
    match = re.fullmatch(r"[x×]?([0-9]{1,6}(?:\.[0-9]{1,8})?)[x×]?", str(value).strip().lower())
    return float(match.group(1)) if match else None


def workbuddy_catalog(_alive):
    url, headers = workbuddy_endpoint()
    connection = http.client.HTTPConnection(url.hostname, url.port, timeout=8)
    try:
        connection.request("GET", "/v1/models?realm=gateway", headers=headers)
        response = connection.getresponse()
        if response.status != 200:
            raise Failure("workbuddy_catalog_unavailable", 503)
        body = decode(response.read(LIMIT + 1))
    finally:
        connection.close()
    items = body.get("data")
    if not isinstance(items, list):
        raise Failure("invalid_workbuddy_catalog")
    for item in items:
        model = item.get("id") if isinstance(item, dict) else None
        if not isinstance(model, str):
            continue
        qualified = model if model.startswith("cn/") else "cn/" + model
        if MODEL_SUFFIX.fullmatch(qualified.removeprefix("cn/")):
            free = qualified == WORKBUDDY_MODEL_ID
            yield {"id": "workbuddy/" + qualified, "name": qualified.removeprefix("cn/"),
                   "source": "workbuddy", "available": free or workbuddy_paid_enabled(),
                   "creditMultiplier": credit_multiplier(item.get("credits"))}


def codex_catalog(alive):
    with tempfile.TemporaryDirectory(prefix="ardor-codex-catalog-") as cwd:
        proc = spawn_codex(cwd)
        rpc = Rpc(proc, alive)
        rpc.deadline = time.monotonic() + 12
        try:
            rpc.call("initialize", {"clientInfo": {"name": "ardor_model_bridge", "version": "1"},
                                    "capabilities": {"experimentalApi": True}})
            rpc.send("initialized", {})
            if not rpc.call("account/read", {}).get("account"):
                raise Failure("codex_login_required", 503)
            cursor = None
            for _ in range(5):
                query = {"limit": 100, "includeHidden": False}
                if cursor is not None:
                    query["cursor"] = cursor
                response = rpc.call("model/list", query)
                for item in response.get("data", []):
                    model = item.get("model") or item.get("id", "")
                    if isinstance(model, str) and MODEL_SUFFIX.fullmatch(model):
                        yield {"id": "codex/" + model, "name": item.get("displayName") or model,
                               "source": "codex", "available": True,
                               "routeDefault": model == os.environ.get("ARDOR_BRIDGE_CODEX_MODEL")}
                cursor = response.get("nextCursor")
                if not cursor:
                    break
        finally:
            stop(proc)


QODER_METADATA = None
QODER_METADATA_REFRESHED_AT = None
QODER_METADATA_LOCK = threading.Lock()


def qoder_catalog_output(alive, image=None):
    docker = setting("QODER_DOCKER_EXE")
    name = "ardor-qoder-catalog-" + uuid.uuid4().hex
    with tempfile.TemporaryDirectory(prefix="ardor-qoder-catalog-") as cwd:
        command = qoder_container(docker, name, image)
        proc = spawn(command if image else command + ["--list-models"], cwd, private_env())
        try:
            deadline = time.monotonic() + (22 if image else 8)
            while True:
                check(deadline, alive)
                try:
                    text, _ = proc.communicate(timeout=0.2)
                    break
                except subprocess.TimeoutExpired:
                    pass
            if proc.returncode:
                raise Failure("qoder_catalog_unavailable", 503)
            return text
        finally:
            stop(proc)
            subprocess.run([docker, "rm", "-f", name], env=private_env(), timeout=10,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)


def qoder_metadata(alive):
    global QODER_METADATA, QODER_METADATA_REFRESHED_AT
    image = setting("QODER_METADATA_IMAGE")
    with QODER_METADATA_LOCK:
        if QODER_METADATA_REFRESHED_AT is None or time.monotonic() - QODER_METADATA_REFRESHED_AT >= 60:
            try:
                data = decode(qoder_catalog_output(alive, image))
            except Failure as exc:
                if exc.status == 499:
                    raise
            else:
                QODER_METADATA = data | {"observedAt": int(time.time() * 1000)}
            QODER_METADATA_REFRESHED_AT = time.monotonic()
        now = int(time.time() * 1000)
        if QODER_METADATA and now - QODER_METADATA["observedAt"] < 300_000:
            return QODER_METADATA
        return {"observedAt": now}


def qoder_option(model, name, available=True, rate=None):
    return {"id": "qoder/" + model, "name": name, "source": "qoder", "available": available,
            "routeDefault": model == os.environ.get("ARDOR_BRIDGE_QODER_MODEL"), "creditMultiplier": rate}


def qoder_catalog(alive):
    if os.environ.get("ARDOR_BRIDGE_QODER_METADATA_IMAGE"):
        try:
            details = qoder_metadata(alive).get("models") or []
        except Failure as exc:
            if exc.status == 499:
                raise
            details = []
        if details:
            for option in details:
                model = option.get("id")
                if isinstance(model, str) and MODEL_SUFFIX.fullmatch(model):
                    yield qoder_option(model, option.get("name") or model,
                                       option.get("available") is True, credit_multiplier(option.get("creditMultiplier")))
            return
    for line in qoder_catalog_output(alive).splitlines():
        label = line.strip()
        if MODEL_SUFFIX.fullmatch(label):
            yield qoder_option("auto" if label.lower() == "auto" else label, label)


CATALOG_LOADERS = {"workbuddy": workbuddy_catalog, "codex": codex_catalog, "qoder": qoder_catalog}
CATALOG_CACHE = {}
CATALOG_LOCK = threading.Lock()


def local_catalog(alive):
    models = {}
    for route, loader in CATALOG_LOADERS.items():
        with CATALOG_LOCK:
            snapshot = CATALOG_CACHE.get(route)
        if snapshot and time.monotonic() - snapshot[0] < 60:
            options = snapshot[1]
        else:
            try:
                options = list(loader(alive))
            except Failure as exc:
                if exc.status == 499:
                    raise
                options = snapshot[1] if snapshot else []
            except (OSError, subprocess.TimeoutExpired):
                options = snapshot[1] if snapshot else []
            else:
                with CATALOG_LOCK:
                    CATALOG_CACHE[route] = (time.monotonic(), options)
        for option in options:
            models[option["id"]] = option
    return {"object": "list", "data": list(models.values())}


ADAPTERS = dict(zip(MODELS, (workbuddy, codex, qoder)))


def text_message(message):
    if (not isinstance(message, dict)
            or message.get("role") not in ("system", "user", "assistant", "developer")
            or message.get("tool_calls") or message.get("function_call")):
        raise Failure("text_only_route", 400)
    content = message.get("content")
    if isinstance(content, list) and content and all(
            isinstance(part, dict) and part.get("type") == "text" and isinstance(part.get("text"), str)
            for part in content):
        content = "\n".join(part["text"] for part in content)
    if not isinstance(content, str):
        raise Failure("text_only_route", 400)
    return {"role": message["role"], "content": content}


def complete(body, alive):
    choice = body.get("model")
    if not isinstance(choice, str):
        raise Failure("unknown_model", 404)
    route, separator, selected_model = choice.partition("/")
    if route not in ADAPTERS:
        raise Failure("unknown_model", 404)
    if separator:
        suffix = selected_model.removeprefix("cn/") if route == "workbuddy" else selected_model
        if not MODEL_SUFFIX.fullmatch(suffix) or (route == "workbuddy" and selected_model != "cn/" + suffix):
            raise Failure("unknown_model", 404)
    raw_messages = body.get("messages")
    if (not isinstance(raw_messages, list) or not raw_messages or body.get("tools")
            or body.get("functions") or body.get("tool_choice") not in (None, "none")):
        raise Failure("text_only_route", 400)
    messages = [text_message(message) for message in raw_messages]
    fmt = body.get("response_format") or {}
    if not isinstance(fmt, dict) or fmt.get("type") not in (None, "text", "json_object"):
        raise Failure("response_format_not_supported", 400)
    structured = fmt.get("type") == "json_object"
    args = (messages, structured, alive)
    text, model, tokens = ADAPTERS[route](*args, selected_model) if separator else ADAPTERS[route](*args)
    if not isinstance(text, str) or not text.strip():
        raise Failure("empty_response")
    if structured:
        decode(text)
    out = {"id": "chatcmpl-" + uuid.uuid4().hex, "object": "chat.completion",
           "created": int(time.time()), "model": route + "/" + model,
           "choices": [{"index": 0, "message": {"role": "assistant", "content": text},
                        "finish_reason": "stop"}]}
    if route == "workbuddy":
        tokens = usage(tokens, "prompt_tokens", "completion_tokens")
    if tokens is not None:
        out["usage"] = tokens
    return out


def completed_sse(result):
    base = {key: result[key] for key in ("id", "created", "model")}
    base["object"] = "chat.completion.chunk"
    message = result["choices"][0]["message"]
    chunks = [
        base | {"choices": [{"index": 0, "delta": message, "finish_reason": None}]},
        base | {"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}]},
    ]
    if "usage" in result:
        chunks.append(base | {"choices": [], "usage": result["usage"]})
    return ("".join("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n" for chunk in chunks)
            + "data: [DONE]\n\n").encode("utf-8")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def alive(self):
        readable, _, _ = select.select([self.connection], [], [], 0)
        return not readable or bool(self.connection.recv(1, socket.MSG_PEEK))

    def send_json(self, status, data):
        payload = json.dumps(data, ensure_ascii=False).encode("utf-8")
        self.send_payload(status, "application/json", payload)

    def send_payload(self, status, content_type, payload):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def read_body(self):
        encoding = self.headers.get("Transfer-Encoding", "").lower().strip()
        if encoding:
            if encoding != "chunked" or self.headers.get("Content-Length") is not None:
                raise Failure("invalid_transfer_encoding", 400)
            data = bytearray()
            while True:
                line = self.rfile.readline(129)
                if not line.endswith(b"\r\n"):
                    raise Failure("invalid_chunk", 400)
                size_field = line[:-2].split(b";", 1)[0]
                if not size_field or any(c not in b"0123456789abcdefABCDEF" for c in size_field):
                    raise Failure("invalid_chunk", 400)
                size = int(size_field, 16)
                if size > LIMIT - len(data):
                    raise Failure("invalid_length", 413)
                if size == 0:
                    if self.rfile.read(2) != b"\r\n":
                        raise Failure("invalid_chunk_trailer", 400)
                    return bytes(data)
                chunk = self.rfile.read(size)
                if len(chunk) != size or self.rfile.read(2) != b"\r\n":
                    raise Failure("invalid_chunk", 400)
                data.extend(chunk)
        try:
            length = int(self.headers.get("Content-Length", 0))
        except ValueError as exc:
            raise Failure("invalid_length", 400) from exc
        if not 0 < length <= LIMIT:
            raise Failure("invalid_length", 413)
        return self.rfile.read(length)

    def do_GET(self):
        if self.path not in ("/v1/ardor/codex-usage", "/v1/ardor/qoder-usage", "/v1/models"):
            self.send_json(404, {"error": {"code": "not_found"}})
            return
        supplied = self.headers.get("Authorization", "").encode()
        if not hmac.compare_digest(supplied, ("Bearer " + self.server.token).encode()):
            self.send_json(401, {"error": {"code": "unauthorized"}})
            return
        if not self.server.capacity.acquire(blocking=False):
            self.send_json(429, {"error": {"code": "bridge_busy"}})
            return
        try:
            if self.path == "/v1/models":
                data = local_catalog(self.alive)
            elif self.path == "/v1/ardor/qoder-usage":
                result = qoder_metadata(self.alive)
                data = {"source": "qoder", "windows": [], "creditBuckets": result.get("creditBuckets") or [],
                        "observedAt": result["observedAt"]}
            else:
                data = codex_source_usage(self.alive)
            self.send_json(200, data)
        except (BrokenPipeError, ConnectionResetError):
            return
        except Failure as exc:
            if exc.status != 499:
                self.send_json(exc.status, {"error": {"code": exc.code}})
        finally:
            self.server.capacity.release()

    def do_POST(self):
        route = "unresolved"
        try:
            self.connection.settimeout(10)
            if self.path != "/v1/chat/completions":
                raise Failure("not_found", 404)
            supplied = self.headers.get("Authorization", "").encode()
            if not hmac.compare_digest(supplied, ("Bearer " + self.server.token).encode()):
                raise Failure("unauthorized", 401)
            raw = self.read_body()
            try:
                body = decode(raw)
            except Failure as exc:
                raise Failure(exc.code, 400) from exc
            model = body.get("model")
            if isinstance(model, str) and model.partition("/")[0] in MODELS:
                route = model.partition("/")[0]
            if not self.server.capacity.acquire(blocking=False):
                raise Failure("bridge_busy", 429)
            try:
                result = complete(body, self.alive)
            finally:
                self.server.capacity.release()
            if body.get("stream") is True:
                self.send_payload(200, "text/event-stream", completed_sse(result))
            else:
                self.send_json(200, result)
            print(f"route={route} status=200 usage={'known' if 'usage' in result else 'unknown'}", flush=True)
        except (BrokenPipeError, ConnectionResetError):
            return
        except Exception as exc:
            if isinstance(exc, TimeoutError):
                exc = Failure("model_timeout", 504)
            if not isinstance(exc, Failure):
                exc = Failure("bridge_failure")
            print(f"route={route} status={exc.status} code={exc.code}", flush=True)
            if exc.status != 499:
                try:
                    self.send_json(exc.status, {"error": {"code": exc.code, "message": exc.code}})
                except OSError:
                    pass


def main():
    token = setting("TOKEN")
    if len(token) < 24:
        raise SystemExit("Use a dedicated bridge token of at least 24 characters")
    address = "127.0.0.1"
    port = int(os.environ.get("ARDOR_BRIDGE_PORT", "18767"))
    with ThreadingHTTPServer((address, port), Handler) as server:
        server.token = token
        server.capacity = threading.BoundedSemaphore(2)
        print(f"Ardor model bridge listening on {address}:{port}", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
