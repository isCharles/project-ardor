import base64
import hashlib
import hmac
import io
import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

import server


def grant(key, payload):
    """Builds a grant the way the backend does, so the test exercises the real contract."""
    body = base64.urlsafe_b64encode(json.dumps(payload).encode()).rstrip(b"=").decode()
    signature = hmac.new(key.encode(), body.encode(), hashlib.sha256).digest()
    return body + "." + base64.urlsafe_b64encode(signature).rstrip(b"=").decode()


class BridgeTests(unittest.TestCase):
    def setUp(self):
        self.body = {"model": "codex", "messages": [{"role": "user", "content": "Synthetic"}]}

    def test_chunked_request_body_accepts_jdk_framing_and_rejects_oversize(self):
        handler = object.__new__(server.Handler)
        handler.headers = {"Transfer-Encoding": "chunked"}
        handler.rfile = io.BytesIO(b"2\r\n{}\r\n0\r\n\r\n")
        self.assertEqual(handler.read_body(), b"{}")
        handler.rfile = io.BytesIO(f"{server.LIMIT + 1:x}\r\n".encode())
        with self.assertRaisesRegex(server.Failure, "invalid_length"):
            handler.read_body()
        handler.headers["Content-Length"] = "2"
        with self.assertRaisesRegex(server.Failure, "invalid_transfer_encoding"):
            handler.read_body()

    def test_tools_and_non_text_content_are_rejected_before_dispatch(self):
        with patch.dict(server.ADAPTERS, codex=lambda *_: self.fail("dispatched")):
            for field in ({"tools": [{"type": "function"}]},
                          {"messages": [{"role": "user", "content": [{"type": "image_url"}]}]},
                          {"messages": [{"role": "tool", "content": "result"}]}):
                with self.assertRaises(server.Failure) as result:
                    server.complete(self.body | field, lambda: True)
                self.assertEqual(result.exception.status, 400)

    def test_text_json_and_unknown_usage(self):
        with patch.dict(server.ADAPTERS, codex=lambda *_: ('{"ok":true}', "fixture", None)):
            result = server.complete(self.body | {"response_format": {"type": "json_object"}}, lambda: True)
        self.assertEqual(result["model"], "codex/fixture")
        self.assertNotIn("usage", result)
        self.assertTrue(json.loads(result["choices"][0]["message"]["content"])["ok"])

    def test_completed_sse_carries_one_answer_and_real_usage(self):
        tokens = {"prompt_tokens": 4, "completion_tokens": 2, "total_tokens": 6}
        body = self.body | {"stream": True, "messages": [
            {"role": "user", "content": [{"type": "text", "text": "Synthetic"}]},
        ]}
        with patch.dict(server.ADAPTERS, codex=lambda *_: ("answer", "fixture", tokens)):
            result = server.complete(body, lambda: True)
        events = server.completed_sse(result).decode().strip().split("\n\n")
        answer, stop, usage = [json.loads(event.removeprefix("data: ")) for event in events[:-1]]
        self.assertEqual(answer["choices"][0]["delta"]["content"], "answer")
        self.assertEqual(stop["choices"][0]["finish_reason"], "stop")
        self.assertEqual(usage["usage"], tokens)
        self.assertEqual(events[-1], "data: [DONE]")

    def test_qualified_model_is_forwarded_without_changing_case(self):
        def respond(_messages, _format, _alive, model):
            self.assertEqual(model, "Qwen3.8-Flash")
            return "answer", model, None

        with patch.dict(server.ADAPTERS, qoder=respond):
            result = server.complete(self.body | {"model": "qoder/Qwen3.8-Flash"}, lambda: True)
        self.assertEqual(result["model"], "qoder/Qwen3.8-Flash")

    def test_model_credit_multiplier_is_distinct_from_request_consumption(self):
        for value, expected in [("0.00x", 0), ("x0.79", 0.79), (0.4, 0.4),
                                (None, None), (True, None), ("0 credits", None)]:
            self.assertEqual(server.credit_multiplier(value), expected)

    def test_qoder_metadata_reuses_recent_provider_data_after_refresh_timeout(self):
        cached = {"models": [{"id": "auto", "creditMultiplier": 0.3}], "observedAt": 100_000}
        with patch.object(server, "QODER_METADATA", cached), patch.object(server, "QODER_METADATA_REFRESHED_AT", 100), \
                patch.dict(os.environ, {"ARDOR_BRIDGE_QODER_METADATA_IMAGE": "fixture"}), \
                patch.object(server.time, "time", return_value=170), \
                patch.object(server.time, "monotonic", return_value=170), \
                patch.object(server, "qoder_catalog_output", side_effect=server.Failure("model_timeout", 504)) as load:
            self.assertEqual(server.qoder_metadata(lambda: True), cached)
            self.assertEqual(server.qoder_metadata(lambda: True), cached)
            load.assert_called_once()

    def test_paid_workbuddy_requires_a_separate_key_and_opt_in(self):
        with patch.dict(os.environ, {"ARDOR_BRIDGE_WORKBUDDY_ALLOW_PAID": "true"}, clear=True):
            with self.assertRaisesRegex(server.Failure, "workbuddy_paid_model_not_enabled"):
                server.workbuddy([], None, lambda: True, "cn/hy4std")

    def test_bad_json_and_empty_result(self):
        body = self.body | {"response_format": {"type": "json_object"}}
        for raw, code in (("bad", "invalid_json"), ("  ", "empty_response")):
            with patch.dict(server.ADAPTERS, codex=lambda *_: (raw, "fixture", None)):
                with self.assertRaisesRegex(server.Failure, code):
                    server.complete(body, lambda: True)

    def test_workbuddy_has_one_fixed_route_and_checks_identity(self):
        body = self.body | {"model": "workbuddy"}
        env = {"ARDOR_BRIDGE_WORKBUDDY_URL": "http://127.0.0.1:58721/v1",
               "ARDOR_BRIDGE_WORKBUDDY_KEY": "mock-only"}
        with patch.dict(os.environ, env), patch.object(server.http.client, "HTTPConnection") as factory:
            conn = factory.return_value
            reply = conn.getresponse.return_value
            reply.status = 429
            with self.assertRaisesRegex(server.Failure, "workbuddy_rate_limited"):
                server.complete(body, lambda: True)
            request = conn.request.call_args
            self.assertEqual(json.loads(request.args[2])["model"], "cn/hy4flash-free")
            self.assertEqual(conn.request.call_count, 1)
            reply.status = 200
            reply.read.return_value = b'{"model":"paid-model"}'
            with self.assertRaisesRegex(server.Failure, "unexpected_workbuddy_model"):
                server.complete(body, lambda: True)

    def test_codex_usage_exposes_only_valid_remaining_windows(self):
        account = {"account": {"email": "fixture@ardor.invalid"}}
        usage = {"rateLimits": {
            "primary": {"usedPercent": 37.5, "windowDurationMins": 300, "resetsAt": 2000},
            "secondary": {"usedPercent": -10, "windowDurationMins": 10080, "resetsAt": 3000},
            "credits": {"balance": "unshared account field"},
        }}
        with patch.object(server, "spawn_codex"), patch.object(server, "stop"), patch.object(server, "Rpc") as rpc:
            rpc.return_value.call.side_effect = [{}, account, usage]
            result = server.codex_source_usage(lambda: True)
        self.assertEqual(result["source"], "codex")
        self.assertEqual(result["windows"], [{"remainingPercent": 62.5, "windowMinutes": 300, "resetsAt": 2000}])
        self.assertEqual(set(result), {"source", "windows", "observedAt"})

    def test_qoder_container_requires_internal_network_and_keeps_workdir_read_only(self):
        env = {"ARDOR_BRIDGE_QODER_DOCKER_NETWORK": "private-models",
               "ARDOR_BRIDGE_QODER_DOCKER_AUTH_VOLUME": "qoder-auth",
               "ARDOR_BRIDGE_QODER_DOCKER_PROXY": "http://egress:3128",
               "ARDOR_BRIDGE_QODER_DOCKER_IMAGE": "qoder-fixture:local"}
        with patch.dict(os.environ, env), patch.object(server.subprocess, "run") as run:
            run.return_value.returncode = 0
            run.return_value.stdout = "false"
            with self.assertRaisesRegex(server.Failure, "qoder_network_unverified"):
                server.qoder_container("docker", "request")
            run.return_value.stdout = "true"
            command = server.qoder_container("docker", "request")
            self.assertIn("--read-only", command)
            self.assertIn("no-new-privileges", command)
            self.assertIn("type=volume,source=qoder-auth,target=/qoder-auth", command)
            self.assertFalse(any("docker.sock" in argument for argument in command))

    def test_exit_timeout_and_cancellation_cleanup(self):
        with tempfile.TemporaryDirectory() as cwd:
            for script, alive, elapsed, expected in (
                    ("import sys; sys.exit(3)", True, 5, "cli_exited"),
                    ("import time; time.sleep(20)", True, 0, "model_timeout"),
                    ("import time; time.sleep(20)", False, 5, "client_disconnected")):
                proc = server.spawn([sys.executable, "-c", script], cwd, server.private_env())
                rpc = server.Rpc(proc, lambda: alive)
                rpc.deadline = time.monotonic() + elapsed
                try:
                    with self.assertRaisesRegex(server.Failure, expected):
                        rpc.next()
                finally:
                    server.stop(proc)
                self.assertIsNotNone(proc.poll())


class PerUserGrantTests(unittest.TestCase):
    KEY = "grant-key-that-is-long-enough-1234"

    def payload(self, **overrides):
        base = {"u": "user-one", "x": int(time.time()) + 300,
                "c": {"codex": "codex-token", "qoder": "qoder-token"}}
        base.update(overrides)
        return base

    def test_grant_is_accepted_only_with_a_matching_signature(self):
        with patch.dict(os.environ, {"ARDOR_BRIDGE_GRANT_KEY": self.KEY}):
            valid = grant(self.KEY, self.payload())
            self.assertEqual(server.grant_credential(server.grant_payload(valid), "codex"), "codex-token")
            self.assertEqual(server.grant_credential(server.grant_payload(valid), "qoder"), "qoder-token")
            self.assertEqual(server.grant_credential(server.grant_payload(valid), "workbuddy"), "")
            # A forged or tampered grant must not unlock a credential.
            self.assertIsNone(server.grant_payload(valid[:-2] + ("aa" if not valid.endswith("aa") else "bb")))
            self.assertIsNone(server.grant_payload(grant("another-key", self.payload())))
            self.assertIsNone(server.grant_payload("not-a-grant"))

    def test_expired_grant_is_rejected(self):
        with patch.dict(os.environ, {"ARDOR_BRIDGE_GRANT_KEY": self.KEY}):
            expired = grant(self.KEY, self.payload(x=int(time.time()) - 1))
            self.assertIsNone(server.grant_payload(expired))

    def test_grant_is_not_usable_without_a_configured_key(self):
        with patch.dict(os.environ, {}, clear=True):
            self.assertIsNone(server.grant_payload(grant(self.KEY, self.payload())))

    def test_per_user_catalog_uses_the_granted_credential(self):
        with patch.dict(os.environ, {"ARDOR_BRIDGE_GRANT_KEY": self.KEY}):
            payload = server.grant_payload(grant(self.KEY, self.payload()))
            identity = {"user": "user-one", "credentials": payload["c"]}
            with patch.object(server, "codex_user_catalog", return_value=iter(
                    [{"id": "codex/gpt-6.2-sol", "name": "GPT-6.2 Sol", "source": "codex", "available": True}])) as catalog:
                with patch.object(server, "qoder_user_catalog", return_value=iter([])) as qoder:
                    with patch.object(server, "workbuddy_catalog", return_value=iter([])):
                        models = server.local_catalog(lambda: True, identity)["data"]
            self.assertEqual([model["id"] for model in models], ["codex/gpt-6.2-sol"])
            catalog.assert_called_once()
            self.assertEqual(catalog.call_args.args[1], "codex-token")
            qoder.assert_called_once()

    def test_per_user_codex_call_uses_the_responses_api_with_the_users_token(self):
        quota = {}
        events = [
            b'data: {"type":"response.output_text.delta","delta":"Hello"}\n',
            b'data: {"type":"response.completed","response":{"usage":{"input_tokens":3,"output_tokens":2}}}\n',
        ]

        class Reply:
            status = 200
            headers = {"x-codex-primary-used-percent": "25", "x-codex-primary-window-minutes": "300"}

            def readline(self):
                return events.pop(0) if events else b""

            def close(self):
                return None

        with patch.object(server, "https_request", return_value=Reply()) as request:
            text, model, tokens = server.codex_user(
                [{"role": "user", "content": "hi"}], False, lambda: True, "gpt-6.2-sol", "codex-token", quota)
        self.assertEqual(text, "Hello")
        self.assertEqual(model, "gpt-6.2-sol")
        self.assertEqual(tokens, {"prompt_tokens": 3, "completion_tokens": 2, "total_tokens": 5})
        self.assertEqual(request.call_args.args[0], "POST")
        self.assertEqual(request.call_args.args[1], "/v1/responses")
        self.assertEqual(request.call_args.args[2], "codex-token")
        body = request.call_args.args[3]
        self.assertFalse(body["store"])
        self.assertTrue(body["stream"])
        self.assertEqual(body["model"], "gpt-6.2-sol")
        self.assertEqual(quota["windows"],
                         [{"remainingPercent": 75.0, "windowMinutes": 300, "resetsAt": None}])

    def test_per_user_quota_error_is_reported_as_an_exhausted_quota(self):
        class Reply:
            status = 200
            headers = {}

            def readline(self):
                return b'data: {"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}}\n'

            def close(self):
                return None

        with patch.object(server, "https_request", return_value=Reply()):
            with self.assertRaisesRegex(server.Failure, "codex_quota_exhausted"):
                server.codex_user([{"role": "user", "content": "hi"}], False, lambda: True,
                                   "gpt-6.2-sol", "codex-token", {})

    def test_per_user_qoder_container_passes_the_token_and_mounts_no_shared_login(self):
        env = {"ARDOR_BRIDGE_QODER_DOCKER_NETWORK": "private-models",
               "ARDOR_BRIDGE_QODER_DOCKER_PROXY": "http://egress:3128",
               "ARDOR_BRIDGE_QODER_METADATA_IMAGE": "qoder-metadata:local"}
        with patch.dict(os.environ, env), patch.object(server.subprocess, "run") as run:
            run.return_value.returncode = 0
            run.return_value.stdout = "true"
            command = server.qoder_user_container("docker", "request", "qoder-token", "/opt/ardor/qoder-infer.mjs")
        self.assertIn("QODERCN_PERSONAL_ACCESS_TOKEN=qoder-token", command)
        self.assertIn("--read-only", command)
        self.assertIn("no-new-privileges", command)
        self.assertFalse(any("qoder-auth" in argument for argument in command))
        self.assertIn("--entrypoint", command)
        self.assertIn("/opt/ardor/qoder-infer.mjs", command)

    def test_the_qoder_inference_prompt_travels_on_standard_input(self):
        """The container command ends at the script path, so the prompt cannot be an argument."""
        script = (Path(__file__).parent / "qoder-infer.mjs").read_text(encoding="utf-8")
        self.assertIn("process.stdin", script)
        self.assertNotIn("process.argv[2]", script)

    def test_the_qoder_prompt_is_written_once_and_not_resent(self):
        """A second write to the same input stream fails, so the retry must not send it again."""
        written = []

        class FakeProcess:
            returncode = 0

            def __init__(self):
                self.calls = 0
                self.stdin = None
                self.stdout = None
                self.stderr = None

            def poll(self):
                return self.returncode

            def wait(self, timeout=None):
                return self.returncode

            def communicate(self, data=None, timeout=None):
                self.calls += 1
                if data is not None:
                    written.append(data)
                if self.calls == 1:
                    raise subprocess.TimeoutExpired("qoder", timeout)
                return ("{}", "")

        process = FakeProcess()
        env = {"ARDOR_BRIDGE_QODER_DOCKER_EXE": "docker",
               "ARDOR_BRIDGE_QODER_DOCKER_NETWORK": "private-models",
               "ARDOR_BRIDGE_QODER_DOCKER_PROXY": "http://egress:3128",
               "ARDOR_BRIDGE_QODER_METADATA_IMAGE": "qoder-metadata:local"}
        with patch.dict(os.environ, env), \
                patch.object(server.subprocess, "run") as run, \
                patch.object(server, "spawn", return_value=process), \
                patch.object(server, "qoder_user_container", return_value=["docker", "run"]), \
                patch.object(server, "decode", return_value={"result": "ok"}):
            run.return_value.returncode = 0
            run.return_value.stdout = "true"
            text, model, usage = server.qoder_user(
                [{"role": "user", "content": "hello"}], False, lambda: True, "Qwen4-Max", "qoder-token")
        self.assertEqual(text, "ok")
        self.assertEqual(len(written), 1, "the prompt must be written exactly once")
        self.assertIn("hello", written[0])


if __name__ == "__main__":
    unittest.main()
