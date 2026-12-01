#!/usr/bin/env python3
"""Explicit, isolated Android-pair test only. Never enables the production collector."""
import argparse
import asyncio
import importlib.util
from pathlib import Path
import secrets
import sys
import threading


ROOT = Path(__file__).resolve().parent


def _load(name, filename):
    spec = importlib.util.spec_from_file_location(name, ROOT / filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


core = _load("android_test_live_core", "collect-diagnostics.py")
network = _load("android_test_network", "live_summary_test_network.py")


class AndroidPairTestAuthorization:
    """One attempt against independently confirmed current local-display snapshots."""

    def __init__(self, sender_identity, receiver_identity, *, authorized, confirmed, plaintext):
        if not (authorized is True and confirmed is True and plaintext is True):
            raise core.LiveFailure("test_authorization_required")
        core.live_cast_identity(sender_identity)
        core.live_cast_identity(receiver_identity)
        core.live_require(sender_identity == receiver_identity)
        self._identity = core.live_encode(sender_identity)
        self._claimed = False
        self._lock = threading.Lock()

    def expected_identity(self):
        return core.live_json(self._identity)

    def claim(self):
        with self._lock:
            if self._claimed:
                raise core.LiveFailure("test_attempt_consumed")
            self._claimed = True


class _AbortWriter:
    def __init__(self, writer):
        self._writer = writer
        self._closed = False

    def write(self, data):
        self._writer.write(data)

    async def drain(self):
        await self._writer.drain()

    def close(self):
        if not self._closed:
            self._closed = True
            self._writer.transport.abort()


class AndroidPairTestTransport:
    """One explicit bound UDP discovery and TCP connection, with no production entry."""

    def __init__(self, binding, authorization, *, clock=None, waiter=None, loop=None, streams=None):
        if not isinstance(authorization, AndroidPairTestAuthorization):
            raise core.LiveFailure("test_authorization_required")
        self.binding, self.authorization = binding, authorization
        self.clock = clock or core.LiveClock()
        self.waiter = waiter or asyncio.wait_for
        self._loop, self._streams = loop, streams

    def _check(self, transport, peer, local):
        try:
            self.binding.check_socket(transport, peer, local)
        except (network.TestNetworkUnavailable, OSError, ValueError) as error:
            raise core.LiveFailure("io") from error

    async def _wait(self, factory, deadline, code):
        return await core.live_wait(factory, deadline, self.clock, code, self.waiter)

    async def _discover(self, loop):
        deadline = self.clock.deadline(1000)
        transport = None
        try:
            transport = self.binding.bind_discovery_socket()
            peer = self.binding.discovery_target()
            transport.connect(peer)
            local = transport.getsockname()
            self._check(transport, peer, local)
            nonce = secrets.token_hex(16)
            request = core.live_encode(dict(protocol=core.LIVE_DISCOVERY_PROTOCOL, version=1, nonce=nonce))
            core.live_require(len(request) <= 256)
            await self._wait(lambda: loop.sock_sendall(transport, request.ljust(256, b" ")),
                             deadline, "discovery_unknown")
            self._check(transport, peer, local)
            data = await self._wait(lambda: loop.sock_recv(transport, 257), deadline, "discovery_unknown")
            self._check(transport, peer, local)
            endpoint = core.live_discovery_reply(data, nonce, peer[0])
            self.clock.remaining(deadline, "discovery_unknown")
            return endpoint
        except (core.DiagnosticError, network.TestNetworkUnavailable, OSError, ValueError) as error:
            raise core.LiveFailure("discovery_unknown") from error
        finally:
            if transport is not None:
                transport.close()

    async def connect(self, sender):
        self.authorization.claim()
        core.live_require(sender == self.binding.discovery_target()[0])
        loop = self._loop or asyncio.get_running_loop()
        peer = await self._discover(loop)
        core.live_require(peer == self.binding.tcp_target(peer[1]))
        deadline = self.clock.deadline(5000)
        transport = connection = client = None
        try:
            transport = self.binding.bind_tcp_socket()
            local = transport.getsockname()
            hello_deadline = None

            async def connect_socket():
                nonlocal hello_deadline
                await loop.sock_connect(transport, peer)
                hello_deadline = self.clock.deadline(5000)

            await self._wait(connect_socket, deadline, "read_timeout")
            self._check(transport, peer, local)

            async def open_streams():
                nonlocal connection
                factory = self._streams or asyncio.open_connection
                connection = await factory(sock=transport, limit=core.MAX_LINE)
                return connection

            reader, writer = await self._wait(open_streams, hello_deadline, "read_timeout")
            client = core.LiveClient(reader, _AbortWriter(writer), self.clock, self.waiter,
                hello_deadline=hello_deadline, transport_check=lambda: self._check(transport, peer, local))
            await client.request("HELLO", {"liveSummary": True}, deadline=hello_deadline)
            return client
        except BaseException as error:
            if client is not None:
                client.close()
            elif connection is not None:
                connection[1].transport.abort()
            if transport is not None:
                transport.close()
            if isinstance(error, (network.TestNetworkUnavailable, OSError, ValueError)):
                raise core.LiveFailure("io") from error
            raise


def _read_identity(path):
    with path.open("rb") as source:
        identity = core.live_json(source.read(core.MAX_LINE + 1))
    core.live_cast_identity(identity)
    return identity


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--authorize-android-pair-test", action="store_true")
    parser.add_argument("--confirmed-local-identities", action="store_true",
                        help="both files were independently confirmed on the two intended phones")
    parser.add_argument("--lan", action="store_true", help="accept plaintext, unauthenticated trusted-LAN risks")
    parser.add_argument("--interface-index", type=int, required=True)
    parser.add_argument("--local-ip", required=True)
    parser.add_argument("--sender", required=True, help="exact sender IPv4 literal, not host:port or DNS")
    parser.add_argument("--permitted-cidr", required=True)
    parser.add_argument("--sender-identity", type=Path, required=True)
    parser.add_argument("--receiver-identity", type=Path, required=True)
    parser.add_argument("--duration", type=int, default=10, help="test collection seconds, 1..30")
    parser.add_argument("--output", type=Path, required=True)
    options = parser.parse_args(argv)
    if not (options.authorize_android_pair_test and options.confirmed_local_identities and options.lan):
        parser.error("Explicit Android-only test authorization, local identity confirmation and --lan are required")
    if not 1 <= options.duration <= 30:
        parser.error("Test duration must be 1..30 seconds")
    print("ANDROID-ONLY ISOLATED TEST: incomplete, plaintext and unauthenticated; "
          "not Windows production activation. Both phones must already grant process collection "
          "permission and the current sender cast must have separate probe consent. "
          "Local identity confirmation is an operator prerequisite, not authenticated pairing. "
          "Source/interface binding constrains egress, not physical ingress.", file=sys.stderr)
    try:
        if sys.platform != "win32":
            raise network.TestNetworkUnavailable("unsupported_platform")
        binding = network.PermittedTestNetwork(options.interface_index, options.local_ip,
                                              options.sender, options.permitted_cidr)
        authorization = AndroidPairTestAuthorization(_read_identity(options.sender_identity),
            _read_identity(options.receiver_identity), authorized=True, confirmed=True, plaintext=True)
        transport = AndroidPairTestTransport(binding, authorization)
        options.output.mkdir(parents=True, exist_ok=True)
        print("Destination: " + str(options.output) +
              "; private incomplete partials retained until explicitly removed.", file=sys.stderr)
        partial, file_error, transport_error = asyncio.run(core.collect_live(options.sender,
            options.duration, options.output, transport.connect, expected_identity=authorization.expected_identity()))
        print(("Incomplete partial: " + str(partial) if partial else "No evidence file opened") +
              "; file=" + (file_error or "unknown") + "; transport=" + (transport_error or "none"),
              file=sys.stderr)
        # Filesystem publication is still unverified, even for an otherwise valid test capture.
        return 1
    except (core.DiagnosticError, network.TestNetworkUnavailable, OSError, ValueError) as error:
        code = error.code if isinstance(error, core.LiveFailure) else "test_unavailable"
        print("Android-only test refused/failed: " + code + ". No retry or fallback.", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("Android-only test interrupted; any partial remains incomplete.", file=sys.stderr)
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
