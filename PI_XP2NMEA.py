"""X-Plane 12 -> NMEA 0183 over TCP. Requires XPPython3 4.8."""
import math
import socket
from datetime import datetime, timezone

from XPPython3 import xp

PORT = 10110
INTERVAL = 0.1
MAX_CLIENTS = 8
POSITION = "sim/flightmodel/position/"
DOUBLES = ("latitude", "longitude", "elevation")
FLOATS = ("groundspeed", "hpath", "psi")


def sentence(body):
    checksum = 0
    for byte in body.encode("ascii"):
        checksum ^= byte
    return f"${body}*{checksum:02X}\r\n"


def coordinate(value, width, hemispheres):
    # Round before splitting degrees so minutes never become 60.0000.
    degrees, minutes = divmod(round(abs(value) * 600000), 600000)
    return f"{degrees:0{width}d}{minutes / 10000:07.4f},{hemispheres[value < 0]}"


def nmea(now, lat, lon, altitude, speed, track, heading):
    if not all(map(math.isfinite, (lat, lon, altitude, speed, track, heading))):
        return b""
    if abs(lat) > 90 or abs(lon) > 180 or speed < 0:
        return b""

    stamp = now.strftime("%H%M%S.%f")[:9]
    pos = coordinate(lat, 2, "NS") + "," + coordinate(lon, 3, "EW")
    knots = speed * 3600 / 1852
    course = f"{round(track, 1) % 360:05.1f}" if speed > 0.1 else ""
    # Simulated GPS fix: ten satellites, not real satellite observations.
    lines = [
        f"GPRMC,{stamp},A,{pos},{knots:.1f},{course},{now:%d%m%y},,",
        f"GPGGA,{stamp},{pos},1,10,0.9,{altitude:.1f},M,,M,,",
        f"GPGLL,{pos},{stamp},A",
        f"GPVTG,{course},T,,M,{knots:.1f},N,{speed * 3.6:.1f},K",
        f"GPHDT,{round(heading, 1) % 360:05.1f},T",
        f"PGRMZ,{altitude / 0.3048:.0f},f,3",
        "GPGSA,A,3,01,02,03,04,05,06,07,08,09,10,,,1.5,0.9,1.2",
        "GPGSV,3,1,10,01,80,090,42,02,70,045,40,03,60,180,38,04,50,270,35",
        "GPGSV,3,2,10,05,40,315,30,06,30,000,25,07,20,135,20,08,10,225,15",
        "GPGSV,3,3,10,09,15,045,28,10,35,110,32",
    ]
    return "".join(map(sentence, lines)).encode("ascii")


class Server:
    def __init__(self, port, host=""):
        self.clients = set()
        self.listener = socket.socket()
        try:
            self.listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self.listener.bind((host, port))
            self.listener.listen(MAX_CLIENTS)
            self.listener.setblocking(False)
        except OSError:
            self.listener.close()
            raise

    def broadcast(self, data):
        # One accept and at most one nonblocking write per client per tick.
        try:
            client, _ = self.listener.accept()
        except BlockingIOError:
            pass
        else:
            if len(self.clients) < MAX_CLIENTS:
                client.setblocking(False)
                self.clients.add(client)
            else:
                client.close()

        if not data:
            return
        for client in self.clients.copy():
            try:
                if client.send(data) == len(data):
                    continue
            except OSError:
                pass
            # Never splice the next sentence onto a truncated TCP write.
            client.close()
            self.clients.remove(client)

    def close(self):
        for client in self.clients:
            client.close()
        self.clients.clear()
        self.listener.close()


class PythonInterface:
    def XPluginStart(self):
        self.server = self.loop = self.menu = None
        return "XP2NMEA", "avibix.xp2nmea", "Stream simulated GPS over TCP"

    def XPluginEnable(self):
        self.refs = [xp.findDataRef(POSITION + key) for key in DOUBLES + FLOATS]
        for key, ref in zip(DOUBLES + FLOATS, self.refs):
            if not ref:
                xp.log(f"XP2NMEA: missing {POSITION}{key}")
                return 0
        self.menu = xp.createMenu(name="XP2NMEA", handler=self.toggle)
        self.status = xp.appendMenuItem(self.menu, "Starting", "status")
        self.action = xp.appendMenuItem(self.menu, "Start", "toggle")
        self.loop = xp.createFlightLoop(self.tick)
        xp.scheduleFlightLoop(self.loop, INTERVAL)
        self.toggle(None, "toggle")
        return 1

    def toggle(self, menu, item):
        if item != "toggle":
            return
        if self.server:
            self.stop_server("Stopped")
            return
        try:
            self.server = Server(PORT)
        except OSError as error:
            self.stop_server(f"TCP {PORT}: {error}")
            return
        # UDP connect selects a local route without transmitting a packet.
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
                probe.connect(("192.0.2.1", 9))
                self.ip = probe.getsockname()[0]
        except OSError:
            self.ip = "LAN IP"
        self.last_status = None
        xp.setMenuItemName(self.menu, self.action, "Stop server")

    def tick(self, elapsed, since_loop, counter, refcon):
        if self.server:
            values = [xp.getDatad(ref) for ref in self.refs[:3]]
            values.extend(xp.getDataf(ref) for ref in self.refs[3:])
            data = nmea(datetime.now(timezone.utc), *values)
            try:
                self.server.broadcast(data)
            except OSError as error:
                self.stop_server(str(error))
                return INTERVAL
            status = f"TCP {self.ip}:{PORT} | Clients: {len(self.server.clients)}"
            if not data:
                status += " | Invalid position"
            if status != self.last_status:
                xp.setMenuItemName(self.menu, self.status, status)
                self.last_status = status
        return INTERVAL

    def stop_server(self, message):
        if self.server:
            self.server.close()
            self.server = None
        xp.log("XP2NMEA: " + message)
        xp.setMenuItemName(self.menu, self.status, message)
        xp.setMenuItemName(self.menu, self.action, "Start server")

    def XPluginDisable(self):
        if self.loop is not None:
            xp.destroyFlightLoop(self.loop)
            self.loop = None
        if self.menu is not None:
            self.stop_server("Stopped")
            xp.destroyMenu(self.menu)
            self.menu = None

    def XPluginStop(self):
        self.XPluginDisable()

    def XPluginReceiveMessage(self, sender, message, param):
        pass
