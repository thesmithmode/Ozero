import importlib.machinery
import importlib.util
from pathlib import Path
import socket
import threading
import unittest
from unittest import mock


HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_tgwss_relay_session", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)


class HelperWarpRelaySessionTest(unittest.TestCase):
    def test_accepts_and_relays_clients_until_stop_is_requested(self):
        stop_requested = threading.Event()
        client = _Client(on_close=stop_requested.set)
        listener = _Listener((client, ("127.0.0.1", 5)))
        session = session_for(listener)
        on_exit = mock.Mock()
        workers = []

        def relay(connection, _token, _mark, _closing, connections, _scope):
            connections.discard(connection)
            connection.close()
            stop_requested.set()

        with mock.patch.object(helper, "upstream_lock", threading.RLock()), \
                mock.patch.object(helper.threading, "Thread") as thread_factory, \
                mock.patch.object(helper.threading, "current_thread", side_effect=lambda: workers[-1]), \
                mock.patch.object(helper, "close_warp_relay_resources") as close_resources, \
                mock.patch.object(helper, "relay_warp_socks_connection", side_effect=relay) as relay:
            def create_worker(*, target, args, **_kwargs):
                worker = _InlineThread(target=target, args=args)
                workers.append(worker)
                return worker

            thread_factory.side_effect = create_worker
            session._serve(on_exit, stop_requested)

        on_exit.assert_not_called()
        relay.assert_called_once_with(
            client, session.token_bytes, session.socket_mark, session.closing, session.connections, session.scope,
        )
        close_resources.assert_called_once_with(session.listener, session.closing, session.connections, session.workers)
        self.assertTrue(client.closed)
        self.assertTrue(session.closing.is_set())
        self.assertEqual(bytearray(32), session.token_bytes)
        self.assertEqual("", session.token)

    def test_worker_failure_is_contained_and_over_capacity_clients_are_closed(self):
        stop_requested = threading.Event()
        failed_client = _Client(on_close=stop_requested.set)
        listener = _Listener((failed_client, ("127.0.0.1", 6)))
        session = session_for(listener)
        on_exit = mock.Mock()
        workers = []

        def fail_relay(connection, _token, _mark, _closing, connections, _scope):
            connections.discard(connection)
            connection.close()
            stop_requested.set()
            raise OSError("closed")

        with mock.patch.object(helper, "upstream_lock", threading.RLock()), \
                mock.patch.object(helper.threading, "Thread") as thread_factory, \
                mock.patch.object(helper.threading, "current_thread", side_effect=lambda: workers[-1]), \
                mock.patch.object(helper, "close_warp_relay_resources"), \
                mock.patch.object(helper, "relay_warp_socks_connection", side_effect=fail_relay):
            def create_worker(*, target, args, **_kwargs):
                worker = _InlineThread(target=target, args=args)
                workers.append(worker)
                return worker

            thread_factory.side_effect = create_worker
            session._serve(on_exit, stop_requested)
        on_exit.assert_not_called()
        self.assertEqual(set(), session.connections)

        stop_requested = threading.Event()
        rejected_client = _Client(on_close=stop_requested.set)
        session = session_for(_Listener((rejected_client, ("127.0.0.1", 7))))
        session.workers = {object() for _ in range(32)}
        with mock.patch.object(helper, "close_warp_relay_resources"), \
                mock.patch.object(helper.threading, "Thread") as thread_factory:
            session._serve(mock.Mock(), stop_requested)
        self.assertTrue(rejected_client.closed)
        thread_factory.assert_not_called()

    def test_worker_start_failure_closes_client_and_unregisters_worker(self):
        client = _Client()
        session = session_for(_Listener((client, ("127.0.0.1", 5))))
        worker = mock.Mock()
        worker.start.side_effect = RuntimeError("thread unavailable")
        on_exit = mock.Mock()
        with mock.patch.object(helper.threading, "Thread", return_value=worker), \
                mock.patch.object(helper, "close_warp_relay_resources"):
            session._serve(on_exit, threading.Event())
        self.assertTrue(client.closed)
        self.assertEqual(set(), session.connections)
        self.assertEqual(set(), session.workers)
        on_exit.assert_called_once_with(1)

    def test_listener_timeout_continues_and_unexpected_accept_failure_is_reported(self):
        stop_requested = threading.Event()

        class StopOnTimeoutListener(_Listener):
            def accept(self):
                stop_requested.set()
                raise socket.timeout()

        session = session_for(StopOnTimeoutListener())
        on_exit = mock.Mock()
        with mock.patch.object(helper, "close_warp_relay_resources"):
            session._serve(on_exit, stop_requested)
        on_exit.assert_not_called()

        session = session_for(_Listener(OSError("listener failed")))
        stop_requested = threading.Event()
        on_exit = mock.Mock()
        with mock.patch.object(helper, "close_warp_relay_resources"):
            session._serve(on_exit, stop_requested)
        on_exit.assert_called_once_with(1)

    def test_close_is_idempotent_and_listener_setup_failure_wipes_token(self):
        session = session_for(_Listener())
        with mock.patch.object(helper, "close_warp_relay_resources") as close_resources:
            session.close()
            session.close()
        close_resources.assert_called_once()

        listener = _Listener()
        listener.bind = mock.Mock(side_effect=OSError("bind failed"))
        with mock.patch.object(helper.socket, "socket", return_value=listener):
            with self.assertRaisesRegex(OSError, "bind failed"):
                helper.WarpRelaySession(helper.WARP_RELAY_FWMARK, mock.Mock())
        self.assertTrue(listener.closed)


def session_for(listener):
    session = object.__new__(helper.WarpRelaySession)
    session.socket_mark = 17
    session.scope = mock.Mock()
    session.token_bytes = bytearray(range(32))
    session.token = "session-token"
    session.listener = listener
    session.closing = threading.Event()
    session.connections = set()
    session.workers = set()
    session._lock = threading.Lock()
    session._close_lock = threading.Lock()
    session._thread = None
    return session


class _Listener:
    def __init__(self, result=None):
        self.results = [result] if result is not None else []
        self.closed = False

    def accept(self):
        result = self.results.pop(0)
        if isinstance(result, BaseException):
            raise result
        return result

    def setsockopt(self, *_args):
        return None

    def bind(self, _address):
        return None

    def listen(self, _backlog):
        return None

    def settimeout(self, _timeout):
        return None

    def getsockname(self):
        return "127.0.0.1", 12345

    def close(self):
        self.closed = True


class _Client:
    def __init__(self, on_close=None):
        self.closed = False
        self.on_close = on_close

    def close(self):
        self.closed = True
        if self.on_close is not None:
            self.on_close()


class _InlineThread:
    def __init__(self, target, args=(), **_kwargs):
        self.target = target
        self.args = args

    def start(self):
        self.target(*self.args)


if __name__ == "__main__":
    unittest.main()
