import socket
import sys
import unittest
from functools import reduce
from operator import xor
from unittest.mock import Mock, patch

with patch.dict(sys.modules, {"XPPython3": Mock()}):
    import PI_LegacyNMEA as plugin


class LegacyTest(unittest.TestCase):
    def check_lines(self, data):
        bodies = []
        for line in data.splitlines(keepends=True):
            self.assertRegex(line, rb"^\$[^*]+\*[0-9A-F]{2}\r\n$")
            self.assertEqual(reduce(xor, line[1:-5]), int(line[-4:-2], 16))
            bodies.append(line[1:-5].decode("ascii"))
        return bodies

    def test_comparison_modes(self):
        values = (48645.12, "261226", -55.5, -37.25, 1000, 0, 80, 87, 7, -250, 90)
        lua = self.check_lines(plugin.packet("lua", *values))
        original = self.check_lines(plugin.packet("original", *values))
        order = ["GLRMC", "GLGGA", "GLGSA", "GLGLL", "GLVTG", "GLGSV", "GLGSV",
                 "PGRMZ", "GPHDT", "PGRMV"]
        self.assertEqual([s[:5] for s in lua], order)
        self.assertEqual([s[:5] for s in original], order[:7] + ["GLGSV"] + order[7:])
        self.assertEqual(lua[0], "GLRMC,133045,A,5530.0000,S,03715.0000,W, 0.0,080.0,261226,7.00,W")
        self.assertEqual(lua[-3:], ["PGRMZ,1000.0,f", "GPHDT,080.0,T", "PGRMV,-250.0,f"])
        self.assertIn(",0.0,,261226,7.00,W", original[0])

    @patch.object(plugin, "PORT", 0)
    @patch.object(plugin, "xp")
    def test_android_tcp(self, xp):
        values = dict(latitude=-55.5, longitude=-37.25, elevation=1000, groundspeed=0,
                      true_psi=90, mag_psi=83, hpath=80, vh_ind_fpm=-1000,
                      zulu_time_sec=48645.12, zulu_day=26, zulu_month=12)
        xp.findDataRef.side_effect = lambda name: name.split("/")[-1]
        xp.getDatad.side_effect = xp.getDataf.side_effect = xp.getDatai.side_effect = values.__getitem__
        p = plugin.PythonInterface()
        p.XPluginStart()
        self.addCleanup(p.XPluginStop)
        self.assertEqual(p.XPluginEnable(), 1)
        xp.scheduleFlightLoop.assert_called_once_with(p.loop, 0.1)
        with socket.create_connection(("127.0.0.1", p.listener.getsockname()[1]), 2) as client:
            with client.makefile("rb") as stream:
                for speed in (0, 51.44444):
                    values["groundspeed"] = speed
                    self.assertEqual(p.tick(0, 0, 0, None), 0.1)
                    data = b"".join(stream.readline() for _ in range(12))
                    lines = self.check_lines(data)
                    self.assertTrue(all(len(line) <= 82 for line in data.splitlines(keepends=True)))
                    self.assertEqual([s[:5] for s in lines], [
                        "GLRMC", "PGRMV", "PGRME", "GLGGA", "GLGSA", "GLGLL", "GLVTG",
                        "PGRMZ", "GPHDT", "GLGSV", "GLGSV", "GLGSV"])
                    self.assertEqual(lines[0].split(",")[1], lines[3].split(",")[1])
                    self.assertIn(",100.0,080.0," if speed else ",0.0,,", lines[0])
                    self.assertEqual(lines[2], "PGRME,4.5,M,6.0,M,7.5,M")
                    self.assertEqual(lines[7], "PGRMZ,3281,f,3")
                    values["zulu_time_sec"] += 0.1
                self.assertEqual(lines[1], "PGRMV,50.66,8.93,-5.08")
        p.XPluginDisable()
        xp.destroyFlightLoop.assert_called_once()
        self.assertIsNone(p.listener)
        self.assertIsNone(p.client)
