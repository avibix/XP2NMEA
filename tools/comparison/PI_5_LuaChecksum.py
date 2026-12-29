"""NMEA.lua (278a666) wire format plus XOR checksums, over XPPython3 TCP."""

import math
import socket
import time

from XPPython3 import xp


PORT = 10125
INTERVAL = 0.1
POSITION = "sim/flightmodel/position/"


def sentence(body):
    checksum = 0
    for byte in body.encode("ascii"):
        checksum ^= byte
    return f"${body}*{checksum:02X}\r\n"


def coordinate(value, width, hemispheres):
    degrees = int(abs(value))
    minutes = (abs(value) - degrees) * 60
    return f"{degrees:0{width}d}{minutes:07.4f},{hemispheres[value < 0]}"


def packet(seconds, date, lat, lon, altitude, speed, heading, magnetic, variation, vsi):
    if not all(map(math.isfinite, (seconds, lat, lon, altitude, speed, heading,
                                   magnetic, variation, vsi))):
        return b""
    if not 0 <= seconds < 86400 or abs(lat) > 90 or abs(lon) > 180 or speed < 0:
        return b""

    stamp = time.strftime("%H%M%S", time.gmtime(int(seconds)))
    pos = coordinate(lat, 2, "NS") + "," + coordinate(lon, 3, "EW")
    knots = speed * 1.943844
    direction = "W" if variation >= 0 else "E"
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
    return "".join(map(sentence, lines)).encode("ascii")


class PythonInterface:
    def XPluginStart(self):
        self.loop = self.listener = self.client = None
        return "NMEA 5 Lua Checksum", "avibix.xp2nmea.test10125", "Test X-Plane NMEA over TCP"

    def XPluginEnable(self):
        fields = ("latitude", "longitude", "elevation", "groundspeed", "vh_ind_fpm")
        fields += ("psi", "magpsi", "magnetic_variation")
        self.refs = {key: xp.findDataRef(POSITION + key) for key in fields}
        self.refs["utc"] = xp.findDataRef("sim/time/zulu_time_sec")
        for key, ref in self.refs.items():
            if ref is None:
                xp.log(f"NMEA 5 Lua: missing DataRef {key}")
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
            xp.log(f"NMEA 5 Lua: start failed on TCP {PORT}: {error}")
            return 0
        xp.log(f"NMEA 5 Lua: listening on TCP {PORT}")
        return 1

    def read_packet(self):
        ref = self.refs
        seconds = xp.getDataf(ref["utc"])
        # Reproduce os.time(os.date("!*t")) from the historical sender.
        date = time.strftime("%d%m%y", time.gmtime(time.mktime(time.gmtime())))
        heading = xp.getDataf(ref["psi"])
        magnetic = xp.getDataf(ref["magpsi"])
        variation = xp.getDataf(ref["magnetic_variation"])
        return packet(seconds, date, xp.getDatad(ref["latitude"]),
                      xp.getDatad(ref["longitude"]), xp.getDatad(ref["elevation"]),
                      xp.getDataf(ref["groundspeed"]), heading, magnetic, variation,
                      xp.getDataf(ref["vh_ind_fpm"]))

    def tick(self, since_last, elapsed, counter, refcon):
        # One client, one nonblocking write per tick. Finish a partial sentence
        # before reading the next position; never queue old fixes.
        if self.client is None:
            try:
                self.client, peer = self.listener.accept()
                self.client.setblocking(False)
                self.tail = b""
                self.last_write = time.monotonic()
                xp.log(f"NMEA 5 Lua: connected {peer}")
            except BlockingIOError:
                return INTERVAL
            except OSError as error:
                self.disconnect()
                xp.log(f"NMEA 5 Lua: accept failed: {error}")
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
