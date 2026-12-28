"""X-Plane 12 -> NMEA 0183 over TCP. Target: XPPython3 4.8.0."""
import json
import math
import socket
import time
from dataclasses import dataclass

from XPPython3 import xp

VERSION = "2.0.0"
DISCOVERY_ADDRESS = ("255.255.255.255", 10111)
DISCOVERY_INTERVAL = 3.0
PORT = 10110
INTERVAL = 0.1
UTC_HUNDREDTHS = False  # Whole seconds for the ProNebo compatibility test.
MAX_CLIENTS = 8
WRITE_TIMEOUT = 5.0
POSITION = "sim/flightmodel/position/"
FIELDS = ("latitude", "longitude", "elevation", "groundspeed", "hpath", "true_psi",
          "magpsi", "vh_ind_fpm")


def log(message):
    xp.log(f"XP2NMEA {message}")
    xp.log()  # Flush connection events for live inspection in XPPython3Log.txt.


def sentence(body):
    checksum = 0
    for byte in body.encode("ascii"):
        checksum ^= byte
    return f"${body}*{checksum:02X}\r\n"


# Simulated GLONASS slots 1–10 use NMEA satellite IDs 65–74.
SATELLITES = "".join(map(sentence, (
    "GLGSA,A,3,65,66,67,68,69,70,71,72,73,74,,,1.5,0.9,1.2",
    "GLGSV,3,1,10,65,80,090,42,66,70,045,40,67,60,180,38,68,50,270,35",
    "GLGSV,3,2,10,69,40,315,30,70,30,000,25,71,20,135,20,72,10,225,15",
    "GLGSV,3,3,10,73,15,045,28,74,35,110,32",
))).encode("ascii")


def coordinate(value, width, hemispheres):
    # Round before splitting degrees so minutes never become 60.0000.
    degrees, minutes = divmod(round(abs(value) * 600000), 600000)
    return f"{degrees:0{width}d}{minutes / 10000:07.4f},{hemispheres[value < 0]}"


def angle(degrees):
    return f"{round(degrees, 1) % 360:05.1f}"


def utc_stamp(seconds):
    if not 0 <= seconds < 86400:
        return None
    if UTC_HUNDREDTHS:
        # Round once, without advancing the date before midnight.
        whole, hundredths = divmod(min(round(seconds * 100), 8639999), 100)
        fraction = f".{hundredths:02d}"
    else:
        whole, fraction = int(seconds), ""
    hours, remainder = divmod(whole, 3600)
    minutes, seconds = divmod(remainder, 60)
    return f"{hours:02d}{minutes:02d}{seconds:02d}{fraction}"


def nmea(stamp, lat, lon, altitude, speed, track, heading, magnetic_heading, vsi_fpm):
    if not all(map(math.isfinite, (lat, lon, altitude, speed, track, heading,
                                   magnetic_heading, vsi_fpm))):
        return b""
    if abs(lat) > 90 or abs(lon) > 180 or speed < 0:
        return b""

    pos = coordinate(lat, 2, "NS") + "," + coordinate(lon, 3, "EW")
    knots = speed * 3600 / 1852
    # East-positive declination, including when headings straddle north.
    variation = (heading - magnetic_heading + 180) % 360 - 180
    direction = "E" if variation >= 0 else "W"
    course = angle(track) if speed > 0.1 else ""
    magnetic_course = angle(track - variation) if speed > 0.1 else ""
    radians = math.radians(track)
    east, north = speed * math.sin(radians), speed * math.cos(radians)
    up = vsi_fpm * 0.3048 / 60
    lines = [
        # RMC requires DDMMYY; X-Plane does not expose a simulation year.
        f"GLRMC,{stamp},A,{pos},{knots:.1f},{course},,{abs(variation):.2f},{direction}",
        f"GLGGA,{stamp},{pos},1,10,0.9,{altitude:.1f},M,,M,,",
        f"GLGLL,{pos},{stamp},A",
        f"GLVTG,{course},T,{magnetic_course},M,{knots:.1f},N,{speed * 3.6:.1f},K",
        f"GPHDT,{angle(heading)},T",
        f"GPHDM,{angle(magnetic_heading)},M",
        f"PGRMZ,{altitude / 0.3048:.0f},f,3",
        f"PGRMV,{east:.2f},{north:.2f},{up:.2f}",
    ]
    return "".join(map(sentence, lines)).encode("ascii") + SATELLITES


def local_ip():
    # Ask the OS for a local route without sending any datagrams or doing DNS.
    for target in ("255.255.255.255", "192.0.2.1"):
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
                probe.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                probe.connect((target, 9))
                address = probe.getsockname()[0]
                if address != "0.0.0.0":
                    return address
        except OSError:
            continue
    return "LAN IP"


@dataclass
class Client:
    peer: str
    tail: bytes = b""
    deadline: float = 0.0
    sent: int = 0


class Server:
    def __init__(self, port, host=""):
        self.clients = {}
        self.last_peer = None
        self.ip = local_ip()
        self.listener = socket.create_server((host, port), backlog=MAX_CLIENTS)
        self.listener.setblocking(False)
        self.next_beacon = 0.0
        self.beacon = json.dumps({
            "service": "XP2NMEA", "version": VERSION,
            "port": self.listener.getsockname()[1], "simulator": "X-Plane 12",
        }).encode("utf-8")

    def announce(self):
        now = time.monotonic()
        if now < self.next_beacon:
            return
        self.next_beacon = now + DISCOVERY_INTERVAL
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
                udp.setblocking(False)
                udp.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                udp.sendto(self.beacon, DISCOVERY_ADDRESS)
        except OSError:
            # Discovery is optional. Retry next interval without interrupting TCP.
            pass

    def accept_client(self):
        try:
            client, (ip, port) = self.listener.accept()
        except BlockingIOError:
            return
        except ConnectionError as error:
            log(f"Accept failed: {error}")
            return
        peer = f"{ip}:{port}"
        if len(self.clients) >= MAX_CLIENTS:
            client.close()
            log(f"Rejected {peer}: client limit")
            return
        try:
            client.setblocking(False)
            local = client.getsockname()[0]
        except OSError as error:
            client.close()
            log(f"Rejected {peer}: {error}")
            return
        if not local.startswith("127."):
            self.ip = local
        self.last_peer = ip
        self.clients[client] = Client(peer)
        log(f"Connected {peer} -> {local}")

    def broadcast(self, data):
        # One write per client per tick. Never queue a history of positions.
        now = time.monotonic()
        for client, state in list(self.clients.items()):
            packet = state.tail or data
            deadline = state.deadline or now + WRITE_TIMEOUT
            try:
                if now >= deadline:
                    raise TimeoutError("write timeout")
                if not packet:
                    continue
                sent = client.send(packet)
                if not sent:
                    raise ConnectionError("zero-byte write")
            except BlockingIOError:
                # Drop unstarted updates, but finish a partially sent one.
                state.deadline = deadline
            except OSError as error:
                client.close()
                del self.clients[client]
                log(f"Disconnected {state.peer}: {error}; TX {state.sent} bytes")
            else:
                if not state.sent:
                    log(f"First TX to {state.peer}: {sent} bytes")
                state.sent += sent
                state.tail = packet[sent:]
                state.deadline = deadline if state.tail else 0.0

    def close(self):
        self.listener.close()
        for client in self.clients:
            client.close()
        self.clients.clear()


class PythonInterface:
    def XPluginStart(self):
        self.server = self.loop = self.menu = self.root_item = None
        log(VERSION)
        return "XP2NMEA", "avibix.xp2nmea", "Stream simulated GPS over TCP"

    def XPluginEnable(self):
        self.refs = {key: xp.findDataRef(POSITION + key) for key in FIELDS}
        self.refs["paused"] = xp.findDataRef("sim/time/paused")
        self.refs["zulu_time_sec"] = xp.findDataRef("sim/time/zulu_time_sec")
        for key, ref in self.refs.items():
            if ref is None:
                log(f"Missing DataRef: {key}")
                return 0
        try:
            self.parent = xp.findPluginsMenu()
            self.root_item = xp.appendMenuItem(self.parent, "XP2NMEA")
            if self.root_item < 0:
                raise RuntimeError("Cannot create Plugins menu entry")
            self.menu = xp.createMenu(parentMenuID=self.parent, parentItem=self.root_item,
                                      handler=self.toggle)
            if self.menu is None:
                raise RuntimeError("Cannot create XP2NMEA submenu")
            self.status = xp.appendMenuItem(self.menu, "Starting", "status")
            self.action = xp.appendMenuItem(self.menu, "Start server", "toggle")
            if min(self.status, self.action) < 0:
                raise RuntimeError("Cannot create XP2NMEA menu items")
            self.loop = xp.createFlightLoop(self.tick)
            if self.loop is None:
                raise RuntimeError("Cannot create flight loop")
            self.start_server()
        except Exception as error:
            self.XPluginDisable()
            log(f"Enable failed: {error}")
            return 0
        return 1

    def toggle(self, menu, item):
        if item != "toggle":
            return
        if self.server:
            self.stop_server("Stopped")
            xp.scheduleFlightLoop(self.loop, 0.0)
        else:
            self.start_server()

    def start_server(self):
        try:
            self.server = Server(PORT)
        except OSError as error:
            self.stop_server(f"TCP {PORT}: {error}")
            return
        self.last_status = self.fix = None
        log(f"Listening on 0.0.0.0:{PORT}; suggested IP {self.server.ip}")
        self.update_status()
        xp.setMenuItemName(self.menu, self.action, "Stop server")
        xp.scheduleFlightLoop(self.loop, INTERVAL)

    def stop_server(self, message):
        if self.server:
            self.server.close()
            self.server = None
        log(message)
        xp.setMenuItemName(self.menu, self.status, message)
        xp.setMenuItemName(self.menu, self.action, "Start server")

    def update_status(self, suffix=""):
        server = self.server
        if not server.clients and server.last_peer:
            suffix = f" | Last: {server.last_peer}"
        elif not suffix and any(state.sent for state in server.clients.values()):
            suffix = " | TX"
        status = f"TCP {server.ip}:{PORT} | Clients: {len(server.clients)}{suffix}"
        if status != self.last_status:
            xp.setMenuItemName(self.menu, self.status, status)
            self.last_status = status

    def read_nmea(self):
        ref = self.refs
        stamp = utc_stamp(xp.getDataf(ref["zulu_time_sec"]))
        if stamp is None:
            return b"", " | Invalid simulator UTC"
        paused = xp.getDatai(ref["paused"])
        if not paused or self.fix is None:
            self.fix = (xp.getDatad(ref["latitude"]), xp.getDatad(ref["longitude"]),
                        xp.getDatad(ref["elevation"]), xp.getDataf(ref["true_psi"]),
                        xp.getDataf(ref["magpsi"]))
        lat, lon, alt, heading, magnetic_heading = self.fix
        speed = 0.0 if paused else xp.getDataf(ref["groundspeed"])
        track = 0.0 if paused else xp.getDataf(ref["hpath"])
        vsi_fpm = 0.0 if paused else xp.getDataf(ref["vh_ind_fpm"])
        data = nmea(stamp, lat, lon, alt, speed, track, heading, magnetic_heading, vsi_fpm)
        if not data:
            self.fix = None
            return b"", " | Invalid position"
        return data, " | Paused" if paused else ""

    def tick(self, since_last, elapsed, counter, refcon):
        if not self.server:
            return 0.0
        suffix = ""
        try:
            self.server.announce()
            self.server.accept_client()
            if self.server.clients:
                data, suffix = self.read_nmea()
                self.server.broadcast(data)
            else:
                self.fix = None
        except OSError as error:
            self.stop_server(str(error))
            return 0.0
        self.update_status(suffix)
        return INTERVAL

    def XPluginDisable(self):
        if self.server:
            self.server.close()
            self.server = None
        if self.loop is not None:
            xp.destroyFlightLoop(self.loop)
            self.loop = None
        if self.menu is not None:
            xp.destroyMenu(self.menu)
            self.menu = None
        if self.root_item is not None and self.root_item >= 0:
            xp.removeMenuItem(self.parent, self.root_item)
        self.root_item = None

    def XPluginStop(self):
        self.XPluginDisable()

    def XPluginReceiveMessage(self, sender, message, param):
        pass
