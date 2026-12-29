import json
import math
import select
import socket
import sys
import unittest
from functools import partial
from unittest.mock import Mock, call, patch

with patch.dict(sys.modules, {"XPPython3": Mock()}):
    import PI_XP2NMEA as plugin

NOW = "133045.12"
VALUES = (-55.5, -37.25, 1000, 51.44444, 80, 90, 83, 5.08)


class NmeaTests(unittest.TestCase):
    def test_calendar_boundaries(self):
        self.assertEqual(plugin.rmc_date(2024, 2, 29, 0), "290224")
        self.assertIsNone(plugin.rmc_date(2026, 2, 29, 0))
        self.assertEqual(plugin.rmc_date(2026, 1, 1, 82800, 7200), "311225")
        self.assertEqual(plugin.rmc_date(2026, 12, 31, 3600, 75600), "010127")
        self.assertIsNone(plugin.rmc_date(2026, 1, 1, 0, float("nan")))

    def test_sentences(self):
        self.assertEqual(plugin.sentence("GPGLL,4916.45,N,12311.12,W,225444,A"),
                         "$GPGLL,4916.45,N,12311.12,W,225444,A*31\r\n")
        data = plugin.nmea(NOW, "261226", *VALUES)
        self.assertIn(b"GLRMC,133045.12,A,5530.0000,S,03715.0000,W,100.0,080.0,261226,7.00,E*", data)
        self.assertIn(b"GLGLL,5530.0000,S,03715.0000,W,133045.12,A*", data)
        self.assertIn(b"GLVTG,080.0,T,073.0,M,100.0,N", data)
        self.assertIn(b"GPHDT,090.0,T*", data)
        self.assertIn(b"GPHDM,083.0,M*", data)
        self.assertIn(b"PGRMV,50.66,8.93,5.08*", data)
        self.assertIn(b"1000.00,M,,M,,", data)
        self.assertIn(b"$PGRME,", data)
        self.assertIn(b"PGRMZ,3281,f,3*", data)
        for line in data.splitlines(keepends=True):
            self.assertLessEqual(len(line), 82)
            self.assertTrue(line.endswith(b"\r\n"))

    def test_edges(self):
        self.assertEqual(plugin.coordinate(89.99999999, 2, "NS"), "9000.0000,N")
        for lat in (91, float("nan"), float("inf")):
            self.assertEqual(plugin.nmea(NOW, "261226", lat, *VALUES[1:]), b"")
        self.assertIn(b"GLVTG,,T,,M,", plugin.nmea(NOW, "261226", 0, 0, 0, 0, 10, 0, 0, 0))

    def test_unavailable_wgs84_does_not_invent_zero_separation(self):
        for height in (None, float("nan"), float("inf"), 0.0):
            data = plugin.nmea(NOW, "261226", *VALUES, ellipsoid=height)
            self.assertNotIn(b"PTNL,GGK", data)
            self.assertIn(b"1000.00,M,,M,,", data)
        data = plugin.nmea(NOW, "261226", *VALUES, ellipsoid=1000.0)
        self.assertIn(b"1000.00,M,0.00,M,,", data)
        self.assertIn(b"EHT1000.00,M*", data)

    def test_north_crossing_and_descent(self):
        data = plugin.nmea(NOW, "261226", 0, 0, 0, 10, 358, 357, 2, -2.54)
        self.assertIn(b",261226,5.00,W*", data)
        self.assertIn(b"GLVTG,358.0,T,003.0,M,", data)
        self.assertIn(b"PGRMV,-0.35,9.99,-2.54*", data)

    def test_satellites_and_checksum(self):
        lines = plugin.nmea(NOW, "261226", *VALUES, ellipsoid=987.75).splitlines()
        self.assertEqual(len(lines), 11 + sum(line.startswith(b"$GLGSV") for line in lines))
        self.assertEqual([line.split(b",")[0] for line in lines[:5]],
                         [b"$GLRMC", b"$PGRMV", b"$PGRME", b"$PTNL", b"$GLGGA"])
        self.assertIn(b"PTNL,GGK,133045.12,122626,5530.0000,S,03715.0000,W,1,", lines[3])
        self.assertIn(b",EHT987.75,M*", lines[3])
        self.assertIn(b"1000.00,M,-12.25,M,,*", lines[4])
        for line in lines:
            self.assertLessEqual(len(line) + 2, 82)
            body, checksum = line[1:].split(b"*")
            value = int(checksum, 16)
            for byte in body:
                value ^= byte
            self.assertEqual(value, 0)
        check_satellites(self, lines)

    def test_low_satellite_visible_but_not_used(self):
        lines = plugin.nmea(NOW, "261226", *VALUES).splitlines()
        check_satellites(self, lines)
        self.assertIn(b",73,02,", b"".join(lines))
        self.assertNotIn(b",73,", next(line for line in lines if line.startswith(b"$GLGSA")))

    def test_sky_tracks_simulator_time_and_position(self):
        baseline = plugin.simulated_sky("261226", "133045", 55, 37, 1000)
        for lat, lon, stamp in [(90, 0, "000000"), (-90, 180, "235959"),
                                (0, -180, "133045"), (55, 37, "143045")]:
            with self.subTest(lat=lat, lon=lon, stamp=stamp):
                sky = plugin.simulated_sky("261226", stamp, lat, lon, 1000)
                self.assertIsNotNone(sky)
                self.assertNotEqual(baseline[-1], sky[-1])
                check_satellites(self, plugin.nmea(stamp, "261226", lat, lon, *VALUES[2:]).splitlines())
        self.assertIsNone(plugin.dilution([(1, 0, 0)] * 4))


def check_satellites(test, lines):
    fields = [line.split(b"*")[0].split(b",") for line in lines]
    gga, = [f for f in fields if f[0] == b"$GLGGA"]
    gsa, = [f for f in fields if f[0] == b"$GLGSA"]
    gsv = [f for f in fields if f[0] == b"$GLGSV"]
    test.assertEqual(gga[6], b"1")
    count = int(gga[7])
    test.assertTrue(4 <= count <= 12)
    test.assertEqual(gsa[1:3], [b"A", b"3"])
    test.assertEqual(gsa[16], gga[8])
    errors, = [f for f in fields if f[0] == b"$PGRME"]
    for dop, error in zip((gsa[16], gsa[17], gsa[15]), errors[1::2]):
        test.assertAlmostEqual(float(dop) * plugin.RANGE_ERROR_M, float(error), delta=0.31)
    test.assertAlmostEqual(math.hypot(float(gsa[16]), float(gsa[17])), float(gsa[15]), delta=0.13)
    test.assertEqual(len(gsv), (int(gsv[0][3]) + 3) // 4)
    for i, f in enumerate(gsv, 1):
        test.assertEqual(f[1:4], [str(len(gsv)).encode(), str(i).encode(), gsv[0][3]])
        test.assertIn(len(f), (8, 12, 16, 20))
        for j in range(4, len(f), 4):
            test.assertTrue(0 <= int(f[j+1]) <= 90 and 0 <= int(f[j+2]) < 360)
            test.assertTrue(0 < int(f[j+3]) <= 99)
    ids = [sat for f in gsv for sat in f[4::4]]
    test.assertEqual(len(set(ids)), int(gsv[0][3]))
    used = gsa[3:3+count]
    test.assertEqual(len(set(used)), count)
    test.assertTrue(set(used) <= set(ids))
    test.assertEqual(gsa[3:15], used + [b""] * (12 - count))
    test.assertTrue(all(65 <= int(prn) <= 88 for prn in ids))


class ServerTests(unittest.TestCase):
    def setUp(self):
        self.server = plugin.Server(0, "127.0.0.1")
        self.addCleanup(self.server.close)

    def connect(self):
        client = socket.create_connection(self.server.listener.getsockname(), 1)
        self.addCleanup(client.close)
        self.assertTrue(select.select([self.server.listener], [], [], 1)[0])
        self.server.accept_client()
        return client

    def test_clients(self):
        first = self.connect()
        self.server.broadcast(b"old")
        self.assertEqual(first.recv(3), b"old")
        second = self.connect()
        self.server.broadcast(b"new")
        for client in (first, second):
            self.assertEqual(client.recv(3), b"new")

    @patch.object(plugin, "MAX_CLIENTS", 1)
    def test_limit(self):
        first = self.connect()
        extra = self.connect()
        self.assertEqual(extra.recv(1), b"")
        self.server.broadcast(b"ok")
        self.assertEqual(first.recv(2), b"ok")

    def test_partial_write_and_temporary_block(self):
        client = Mock()
        self.server.clients[client] = plugin.Client("slow")
        client.send.side_effect = [BlockingIOError, 2, BlockingIOError, 2, 4]
        for data in (b"drop", b"abcd", b"skip", b"skip", b"live"):
            self.server.broadcast(data)
        self.assertEqual(client.send.call_args_list, [
            call(b"drop"), call(b"abcd"), call(b"cd"), call(b"cd"), call(b"live")])
        client.close.assert_not_called()

    def test_timeout_and_disconnect_are_isolated(self):
        healthy = self.connect()
        slow, failed = Mock(), Mock()
        slow.send.side_effect = BlockingIOError
        failed.send.side_effect = BrokenPipeError
        self.server.clients.update({slow: plugin.Client("slow"), failed: plugin.Client("failed")})
        with patch.object(plugin.time, "monotonic", side_effect=[1, 1 + plugin.WRITE_TIMEOUT]):
            self.server.broadcast(b"a")
            slow.close.assert_not_called()
            self.server.broadcast(b"b")
        slow.close.assert_called_once()
        failed.close.assert_called_once()
        self.assertEqual(len(self.server.clients), 1)
        self.assertEqual(healthy.recv(1) + healthy.recv(1), b"ab")


class LifecycleTests(unittest.TestCase):
    def setUp(self):
        self.xp = Mock(spec_set=[
            "worldToLocal", "log", "findDataRef", "getDatad", "getDataf", "getDatai", "findPluginsMenu",
            "appendMenuItem", "createMenu", "setMenuItemName", "destroyMenu", "removeMenuItem",
            "createFlightLoop", "scheduleFlightLoop", "destroyFlightLoop",
        ])
        self.xp.findDataRef.side_effect = lambda name: name
        self.xp.appendMenuItem.side_effect = [4, 0, 1] * 2
        self.values = dict(zip(("latitude", "longitude", "elevation", "groundspeed",
                                "hpath", "true_psi", "mag_psi", "local_vy"), VALUES))
        self.xp.worldToLocal.side_effect = lambda lat, lon, alt: (0, alt, 0)
        self.values.update(local_vx=0, local_vz=0, paused=0, zulu_time_sec=48645.12, zulu_day=26, zulu_month=12,
                           ellipsoid_height=3400.0)
        self.xp.getDatai.side_effect = self.xp.getDatad.side_effect = self.xp.getDataf.side_effect = (
            lambda path: self.values[path.split("/")[-1]])
        overrides = patch.multiple(plugin, xp=self.xp, PORT=0, DISCOVERY_ADDRESS=("127.0.0.1", 10111),
                                   Server=partial(plugin.Server, host="127.0.0.1"))
        overrides.start()
        self.addCleanup(overrides.stop)
        self.p = plugin.PythonInterface()
        self.p.XPluginStart()
        self.addCleanup(self.p.XPluginStop)

    def tick(self):
        return self.p.tick(0, 0, 0, None)

    def test_idle_discovery(self):
        self.assertEqual(self.p.XPluginEnable(), 1)
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as receiver:
            receiver.bind(("127.0.0.1", 0))
            receiver.settimeout(1)
            with patch.object(plugin, "DISCOVERY_ADDRESS", receiver.getsockname()), \
                    patch.object(plugin.time, "monotonic", side_effect=[10, 12.9, 13]):
                self.tick()
                self.assertEqual(json.loads(receiver.recv(1024)), {
                    "service": "XP2NMEA", "version": "2.2.1", "simulator": "X-Plane 12",
                    "port": self.p.server.listener.getsockname()[1],
                })
                self.tick()
                self.assertFalse(select.select([receiver], [], [], 0)[0])
                self.tick()
                self.assertEqual(receiver.recv(1024), self.p.server.beacon)

    def test_discovery_failure_keeps_tcp_running(self):
        self.assertEqual(self.p.XPluginEnable(), 1)
        with patch.object(socket, "socket", side_effect=OSError("UDP unavailable")):
            self.assertEqual(self.tick(), plugin.INTERVAL)
        with socket.create_connection(self.p.server.listener.getsockname(), 1) as client:
            self.tick()
            self.assertTrue(client.recv(1024).startswith(b"$GLRMC"))

    def test_idle_stop_restart_and_reenable(self):
        for _ in range(2):
            self.assertEqual(self.p.XPluginEnable(), 1)
            listener = self.p.server.listener
            self.assertEqual(self.tick(), plugin.INTERVAL)
            self.xp.getDatad.assert_not_called()
            self.xp.getDatai.assert_not_called()
            self.xp.getDataf.assert_not_called()
            self.p.toggle(None, "toggle")
            self.assertEqual(listener.fileno(), -1)
            self.xp.scheduleFlightLoop.assert_called_with(self.p.loop, 0.0)
            self.assertEqual(self.tick(), 0.0)
            self.p.toggle(None, "toggle")
            self.xp.scheduleFlightLoop.assert_called_with(self.p.loop, plugin.INTERVAL)
            listener = self.p.server.listener
            self.p.XPluginDisable()
            self.assertEqual(listener.fileno(), -1)
            self.assertIsNone(self.p.server)
        self.p.XPluginStop()
        self.assertEqual(self.xp.destroyFlightLoop.call_count, 2)
        self.assertEqual(self.xp.destroyMenu.call_count, 2)
        self.assertEqual(self.xp.removeMenuItem.call_args_list,
                         [call(self.xp.findPluginsMenu.return_value, 4)] * 2)

    def test_menu_creation_failure(self):
        self.xp.createMenu.return_value = None
        self.assertEqual(self.p.XPluginEnable(), 0)
        self.assertIsNone(self.p.server)
        self.xp.removeMenuItem.assert_called_once_with(self.xp.findPluginsMenu.return_value, 4)
        self.xp.createFlightLoop.assert_not_called()

    def test_subitem_failure(self):
        self.xp.appendMenuItem.side_effect = [4, 0, -1]
        self.assertEqual(self.p.XPluginEnable(), 0)
        self.xp.destroyMenu.assert_called_once()
        self.xp.removeMenuItem.assert_called_once()
        self.assertIsNone(self.p.server)

    def test_missing_dataref(self):
        self.xp.findDataRef.side_effect = lambda path: None if path.endswith("true_psi") else path
        self.assertEqual(self.p.XPluginEnable(), 0)
        self.xp.createMenu.assert_not_called()

    def test_schedule_failure_closes_open_port(self):
        listeners = []

        def fail_schedule(loop, interval):
            listeners.append(self.p.server.listener)
            raise RuntimeError("Cannot schedule callback")

        self.xp.scheduleFlightLoop.side_effect = fail_schedule
        self.assertEqual(self.p.XPluginEnable(), 0)
        self.assertEqual(listeners[0].fileno(), -1)
        self.xp.destroyFlightLoop.assert_called_once()
        self.xp.removeMenuItem.assert_called_once()

    @patch.object(plugin, "datetime")
    def test_zulu_calendar_uses_only_pc_year(self, clock):
        clock.now.return_value.year = 2026
        self.assertEqual(self.p.XPluginEnable(), 1)
        self.values.update(zulu_day=30, zulu_month=4, zulu_time_sec=86399.99)
        self.assertIn(b",300426,7.00,E*", self.p.read_nmea()[0])
        self.values.update(zulu_day=31)
        self.assertEqual(self.p.read_nmea(), (b"", " | Invalid simulator date"))
        self.values.update(zulu_day=1, zulu_month=5, zulu_time_sec=0.0)
        self.assertIn(b",010526,7.00,E*", self.p.read_nmea()[0])
        clock.now.assert_called_with(plugin.timezone.utc)

    @patch.object(plugin, "datetime")
    def test_legacy_calendar_with_local_midnight(self, clock):
        clock.now.return_value.year = 2026
        self.xp.findDataRef.side_effect = lambda path: None if path.endswith("zulu_day") else path
        self.assertEqual(self.p.XPluginEnable(), 1)
        self.values.update(current_day=1, current_month=5, local_time_sec=7200, zulu_time_sec=82800)
        self.assertIn(b",300426,7.00,E*", self.p.read_nmea()[0])

    def test_missing_ellipsoid_never_invents_geoid(self):
        self.xp.findDataRef.side_effect = lambda name: None if name.endswith("ellipsoid_height") else name
        self.assertEqual(self.p.XPluginEnable(), 1)
        data, _ = self.p.read_nmea()
        self.assertIn(b"1000.00,M,,M,,", data)
        self.assertNotIn(b"PTNL,GGK", data)

    def test_simulator_utc_midnight_and_time_changes(self):
        self.assertEqual(self.p.XPluginEnable(), 1)
        for seconds, expected in [(86399.9921875, b"235959.99"), (0.0, b"000000.00"),
                                  (59.999, b"000100.00"), (48645.12, b"133045.12"),
                                  (3600.01, b"010000.01")]:
            with self.subTest(seconds=seconds):
                self.values["zulu_time_sec"] = seconds
                data, status = self.p.read_nmea()
                self.assertEqual(status, "")
                rmc, _, _, ggk, gga, gll = [line.split(b",") for line in data.splitlines()[:6]]
                self.assertEqual(ggk[2], expected)
                self.assertEqual([rmc[1], gga[1], gll[5]], [expected] * 3)
        self.xp.getDataf.assert_any_call("sim/time/zulu_time_sec")

    def test_ten_distinct_fixes_per_simulator_second(self):
        self.assertEqual(self.p.XPluginEnable(), 1)
        for tick in range(10):
            self.values["zulu_time_sec"] = 48645 + tick / 10
            data, _ = self.p.read_nmea()
            expected = f"133045.{tick}0".encode()
            rmc, _, _, _, gga = data.splitlines()[:5]
            self.assertEqual(rmc.split(b",")[1], expected)
            self.assertEqual(gga.split(b",")[1], expected)

    def test_invalid_simulator_utc_has_no_system_fallback(self):
        self.assertEqual(self.p.XPluginEnable(), 1)
        for seconds in (-1, 86400, float("nan"), float("inf")):
            self.values["zulu_time_sec"] = seconds
            self.assertEqual(self.p.read_nmea(), (b"", " | Invalid simulator UTC"))
        self.values["zulu_time_sec"] = 1.25
        self.assertIn(b"$GLRMC,000001.25,", self.p.read_nmea()[0])

    def test_recover_invalid_position_while_paused(self):
        self.assertEqual(self.p.XPluginEnable(), 1)
        self.values["paused"] = 1
        self.values["latitude"] = float("nan")
        self.assertEqual(self.p.read_nmea(), (b"", " | Invalid position"))
        self.values["latitude"] = 42
        data, status = self.p.read_nmea()
        self.assertIn(b"4200.0000,N", data)
        self.assertEqual(status, " | Paused")

    def test_busy_port_can_retry(self):
        with socket.create_server(("127.0.0.1", 0)) as busy:
            plugin.PORT = busy.getsockname()[1]
            self.assertEqual(self.p.XPluginEnable(), 1)
            self.assertIsNone(self.p.server)
            self.xp.scheduleFlightLoop.assert_not_called()
        self.p.toggle(None, "toggle")
        self.assertIsNotNone(self.p.server)

    def test_pause_resume_and_true_heading(self):
        self.assertEqual(self.p.XPluginEnable(), 1)
        listener = self.p.server.listener
        with socket.create_connection(listener.getsockname(), 1) as client:
            self.assertTrue(select.select([listener], [], [], 1)[0])
            with client.makefile("rb") as stream:
                def read_fix():
                    self.assertEqual(self.tick(), plugin.INTERVAL)
                    lines = []
                    for _ in range(17):
                        line = stream.readline()
                        lines.append(line)
                        if line.startswith(b"$GLGSV,"):
                            total, page = line.split(b",")[1:3]
                            if page == total:
                                return b"".join(lines)
                    self.fail("Missing final GSV page")

                live = read_fix()
                self.assertIn(b"$GLRMC,133045.12,", live)
                self.assertIn(b"GPHDT,090.0,T*", live)
                self.assertIn(b"GLVTG,080.0,T,073.0,M,100.0,N", live)
                self.assertIn(b"PGRMV,50.66,8.93,5.08*", live)
                self.assertIn(b"1000.00,M,36.32,M,,", live)
                self.assertIn(b"EHT1036.32,M*", live)
                self.xp.getDatad.assert_any_call("sim/flightmodel2/position/ellipsoid_height")
                check_satellites(self, live.splitlines())
                self.values["latitude"] = 10
                self.values["mag_psi"] = 99
                self.values["ellipsoid_height"] = 3300
                self.values["paused"] = 1
                paused = read_fix()
                self.assertIn(b"$GLRMC,133045.12,", paused)
                self.values["zulu_time_sec"] = 7200.5
                self.assertIn(b"$GLRMC,020000.50,", read_fix())
                self.assertIn(b"5530.0000,S", paused)
                self.assertIn(b"GLVTG,,T,,M,0.0,N,0.0,K", paused)
                self.assertIn(b"GPHDM,083.0,M*", paused)
                self.assertIn(b"EHT1036.32,M*", paused)
                self.assertIn(b"PGRMV,0.00,0.00,0.00*", paused)
                self.values["paused"] = 0
                self.assertIn(b"1000.0000,N", read_fix())
        self.xp.getDatai.assert_any_call("sim/time/paused")
        self.xp.getDataf.assert_any_call("sim/flightmodel/position/true_psi")

    def test_short_connection_leaves_diagnostics(self):
        self.assertEqual(self.p.XPluginEnable(), 1)
        server = self.p.server
        server.ip = "192.168.0.10"
        with socket.create_connection(server.listener.getsockname(), 1) as client:
            self.assertTrue(select.select([server.listener], [], [], 1)[0])
            self.tick()
            self.tick()
            self.assertIn("Clients: 1 | TX", self.p.last_status)
            self.assertEqual(server.ip, "192.168.0.10")
            # Simulate a write failure on the next tick.
            next(iter(server.clients)).close()
            self.tick()
        self.assertIn("Clients: 0 | Last: 127.0.0.1", self.p.last_status)
        events = [entry.args[0] for entry in self.xp.log.call_args_list if entry.args]
        self.assertTrue(any("Connected 127.0.0.1:" in e for e in events))
        self.assertEqual(sum("First TX" in e for e in events), 1)
        self.assertTrue(any("Disconnected 127.0.0.1:" in e and "bytes" in e for e in events))
        self.assertFalse(any("$GLRMC" in e for e in events))
