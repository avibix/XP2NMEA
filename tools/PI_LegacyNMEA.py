"""Single-file XPPython3 test plugin. Install in Resources/plugins/PythonPlugins."""

import math
import socket
import time
from datetime import datetime, timezone

from XPPython3 import xp


MODE = "android"  # android: GPS output; original: Lua order; lua: checksum-only comparison
PORT = 10110
INTERVAL = 0.1
POSITION = "sim/flightmodel/position/"


def sentence(body):
    checksum = 0
    for byte in body.encode("ascii"):
        checksum ^= byte
    return f"${body}*{checksum:02X}\r\n"


def coordinate(value, width, hemispheres, lua):
    degrees = int(abs(value))
    minutes = round((abs(value) - degrees) * 60, 4)
    if not lua and minutes == 60:
        degrees += 1
        minutes = 0
    return f"{degrees:0{width}d}{minutes:07.4f},{hemispheres[value < 0]}"


def packet(mode, seconds, date, lat, lon, altitude, speed, heading, magnetic, variation, vsi, track):
    if not all(map(math.isfinite, (seconds, lat, lon, altitude, speed, heading,
                                   magnetic, variation, vsi, track))):
        return b""
    if not 0 <= seconds < 86400 or abs(lat) > 90 or abs(lon) > 180 or speed < 0:
        return b""

    lua = mode == "lua"
    hundredths = min(round(seconds * 100), 8639999)
    stamp = time.strftime("%H%M%S", time.gmtime(int(seconds) if lua else hundredths // 100))
    if not lua:
        stamp += f".{hundredths % 100:02d}"
    pos = coordinate(lat, 2, "NS", lua) + "," + coordinate(lon, 3, "EW", lua)
    knots = speed * 1.943844
    direction = "W" if variation >= 0 else "E"
    if lua:
        # NMEA.lua (278a666): preserve the padding, satellite pages and units,
        # including its nonstandard Garmin fields, for a checksum-only A/B test.
        lines = (
            f"GLRMC,{stamp},A,{pos},{knots:4.1f},{heading:05.1f},{date},{abs(variation):.2f},{direction}",
            f"GLGGA,{stamp},{pos},1,10,0.9,{altitude:.1f},M,0.0,M,,",
            "GLGSA,A,3,01,02,03,04,05,06,07,08,09,10,11,12,1.2,0.9,1.5",
            f"GLGLL,{pos},{stamp},A",
            f"GLVTG,{heading:05.1f},T,{magnetic:05.1f},M,{knots:4.1f},N,{knots * 1.852:4.1f},K",
            "GLGSV,2,1,10,01,80,090,42,02,70,045,40,03,60,180,38,04,50,270,35",
            "GLGSV,2,2,10,05,40,315,30,06,30,000,25,07,20,135,20,08,10,225,15,09,05,045,10",
            f"PGRMZ,{altitude:.1f},f",
            f"GPHDT,{heading:05.1f},T",
            f"PGRMV,{vsi:.1f},f",
        )
    else:
        def angle(value):
            return f"{round(value, 1) % 360:05.1f}"

        course = angle(track) if speed > 0.1 else ""
        mag_course = angle(track + variation) if speed > 0.1 else ""
        east = speed * math.sin(math.radians(track))
        north = speed * math.cos(math.radians(track))
        rmc = f"GLRMC,{stamp},A,{pos},{knots:.1f},{course},{date},{abs(variation):.2f},{direction}"
        velocity = f"PGRMV,{east:.2f},{north:.2f},{vsi * 0.3048 / 60:.2f}"
        navigation = (
            f"GLGGA,{stamp},{pos},1,10,0.9,{altitude:.1f},M,,M,,",
            "GLGSA,A,3,65,66,67,68,69,70,71,72,73,74,,,1.5,0.9,1.2",
            f"GLGLL,{pos},{stamp},A",
            f"GLVTG,{course},T,{mag_course},M,{knots:.1f},N,{speed * 3.6:.1f},K",
        )
        # Ten simulated GLONASS satellites, at most four per GSV sentence.
        sky = (
            "GLGSV,3,1,10,65,80,090,42,66,70,045,40,67,60,180,38,68,50,270,35",
            "GLGSV,3,2,10,69,40,315,30,70,30,000,25,71,20,135,20,72,10,225,15",
            "GLGSV,3,3,10,73,05,045,10,74,35,110,32",
        )
        instruments = (f"PGRMZ,{altitude / 0.3048:.0f},f,3", f"GPHDT,{angle(heading)},T")
        if mode == "android":
            # Android attaches untimed fields to the open RMC, then closes the
            # fix on GGA and the dashboard snapshot on the last GSV page.
            lines = (rmc, velocity, "PGRME,4.5,M,6.0,M,7.5,M", *navigation, *instruments, *sky)
        else:
            lines = (rmc, *navigation, *sky, *instruments, velocity)
    return "".join(map(sentence, lines)).encode("ascii")


class PythonInterface:
    def XPluginStart(self):
        self.loop = self.listener = self.client = None
        return "Legacy NMEA Test", "avibix.xp2nmea.legacy", "Test X-Plane NMEA over TCP"

    def XPluginEnable(self):
        if MODE not in ("android", "original", "lua"):
            xp.log(f"Legacy NMEA: unknown mode {MODE}")
            return 0
        fields = ("latitude", "longitude", "elevation", "groundspeed", "vh_ind_fpm")
        if MODE == "lua":
            fields += ("psi", "magpsi", "magnetic_variation")
        else:
            fields += ("true_psi", "mag_psi", "hpath")
            self.day = xp.findDataRef("sim/cockpit2/clock_timer/zulu_day")
            self.month = xp.findDataRef("sim/cockpit2/clock_timer/zulu_month")
        self.refs = {key: xp.findDataRef(POSITION + key) for key in fields}
        self.refs["utc"] = xp.findDataRef("sim/time/zulu_time_sec")
        for key, ref in self.refs.items():
            if ref is None:
                xp.log(f"Legacy NMEA: missing DataRef {key}")
                return 0
        try:
            self.listener = socket.create_server(("", PORT))
            self.listener.setblocking(False)
            self.loop = xp.createFlightLoop(self.tick)
            if self.loop is None:
                raise RuntimeError("Cannot create flight loop")
            xp.scheduleFlightLoop(self.loop, INTERVAL)
        except Exception as error:
            self.XPluginDisable()
            xp.log(f"Legacy NMEA: start failed on TCP {PORT}: {error}")
            return 0
        xp.log(f"Legacy NMEA: {MODE}, listening on TCP {PORT}")
        return 1

    def read_packet(self):
        ref = self.refs
        seconds = xp.getDataf(ref["utc"])
        if MODE == "lua":
            # Reproduce os.time(os.date("!*t")) from the historical sender.
            date = time.strftime("%d%m%y", time.gmtime(time.mktime(time.gmtime())))
            heading = xp.getDataf(ref["psi"])
            magnetic = xp.getDataf(ref["magpsi"])
            variation = xp.getDataf(ref["magnetic_variation"])
            track = heading
        else:
            calendar = datetime.now(timezone.utc)
            if self.day is not None and self.month is not None:
                try:
                    calendar = calendar.replace(day=xp.getDatai(self.day), month=xp.getDatai(self.month))
                except ValueError:
                    return b""
            date = calendar.strftime("%d%m%y")
            heading = xp.getDataf(ref["true_psi"])
            magnetic = xp.getDataf(ref["mag_psi"])
            variation = (magnetic - heading + 180) % 360 - 180  # west positive
            track = xp.getDataf(ref["hpath"])
        return packet(MODE, seconds, date, xp.getDatad(ref["latitude"]),
                      xp.getDatad(ref["longitude"]), xp.getDatad(ref["elevation"]),
                      xp.getDataf(ref["groundspeed"]), heading, magnetic, variation,
                      xp.getDataf(ref["vh_ind_fpm"]), track)

    def tick(self, since_last, elapsed, counter, refcon):
        # One client, one nonblocking write per tick. Finish a partial sentence
        # before reading the next position; never queue old fixes.
        if self.client is None:
            try:
                self.client, peer = self.listener.accept()
                self.client.setblocking(False)
                self.tail = b""
                self.last_write = time.monotonic()
                xp.log(f"Legacy NMEA: connected {peer}")
            except BlockingIOError:
                return INTERVAL
            except OSError as error:
                self.disconnect()
                xp.log(f"Legacy NMEA: accept failed: {error}")
                return INTERVAL
        data = self.tail or self.read_packet()
        if data:
            try:
                sent = self.client.send(data)
                if not sent:
                    raise ConnectionError("zero-byte write")
                self.tail = data[sent:]
                self.last_write = time.monotonic()
            except BlockingIOError:
                if time.monotonic() - self.last_write >= 5:
                    self.disconnect()
            except OSError:
                self.disconnect()
        return INTERVAL

    def disconnect(self):
        if self.client is not None:
            self.client.close()
            self.client = None

    def XPluginDisable(self):
        if self.loop is not None:
            xp.destroyFlightLoop(self.loop)
            self.loop = None
        self.disconnect()
        if self.listener is not None:
            self.listener.close()
            self.listener = None

    def XPluginStop(self):
        self.XPluginDisable()

    def XPluginReceiveMessage(self, sender, message, param):
        pass
