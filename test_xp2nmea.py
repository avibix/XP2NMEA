import select
import socket
import sys
import unittest
from datetime import datetime, timezone
from unittest.mock import Mock, patch

sdk = Mock()
with patch.dict(sys.modules, {"XPPython3": sdk}):
    import PI_XP2NMEA as plugin

NOW = datetime(2026, 12, 26, 13, 30, 45, 120000, timezone.utc)
VALUES = (-55.5, -37.25, 1000, 51.44444, 80, 90)


class Tests(unittest.TestCase):
    def test_sentences(self):
        self.assertEqual(plugin.sentence("GPGLL,4916.45,N,12311.12,W,225444,A"),
                         "$GPGLL,4916.45,N,12311.12,W,225444,A*31\r\n")
        data = plugin.nmea(NOW, *VALUES)
        self.assertIn(b"GPRMC,133045.12,A,5530.0000,S,03715.0000,W,100.0,080.0,261226", data)
        self.assertIn(b"GPHDT,090.0,T*", data)
        self.assertIn(b"1000.0,M,", data)
        self.assertIn(b"PGRMZ,3281,f,3*", data)
        for line in data.splitlines(keepends=True):
            self.assertLessEqual(len(line), 82)
            self.assertTrue(line.endswith(b"\r\n"))

    def test_edges(self):
        self.assertEqual(plugin.coordinate(89.99999999, 2, "NS"), "9000.0000,N")
        for lat in (91, float("nan"), float("inf")):
            self.assertEqual(plugin.nmea(NOW, lat, *VALUES[1:]), b"")
        self.assertIn(b"GPVTG,,T,", plugin.nmea(NOW, 0, 0, 0, 0, 10, 0))

    def test_clients(self):
        server = plugin.Server(0, "127.0.0.1")
        self.addCleanup(server.close)
        address = server.listener.getsockname()
        with socket.create_connection(address, 1) as first:
            self.assertTrue(select.select([server.listener], [], [], 1)[0])
            server.broadcast(b"old")
            self.assertEqual(first.recv(3), b"old")
            with socket.create_connection(address, 1) as second:
                self.assertTrue(select.select([server.listener], [], [], 1)[0])
                server.broadcast(b"new")
                for client in (first, second):
                    self.assertEqual(client.recv(3), b"new")

    @patch.object(plugin, "PORT", 0)
    def test_lifecycle(self):
        xp = sdk.xp
        xp.getDatad.side_effect = VALUES[:3]
        xp.getDataf.side_effect = VALUES[3:]
        p = plugin.PythonInterface()
        p.XPluginStart()
        self.addCleanup(p.XPluginStop)
        self.assertEqual(p.XPluginEnable(), 1)
        listener = p.server.listener
        self.assertEqual(p.tick(0, 0, 0, None), 0.1)
        p.toggle(None, "toggle")
        self.assertEqual(listener.fileno(), -1)
        p.toggle(None, "toggle")
        p.XPluginDisable()
        self.assertIsNone(p.server)
        xp.destroyFlightLoop.assert_called_once()
