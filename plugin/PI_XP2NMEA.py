"""X-Plane 12 -> NMEA 0183 over TCP. Target: XPPython3 4.8.0."""
import json
import math
import socket
import time
from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from functools import lru_cache

from XPPython3 import xp

VERSION = "2.2.0"
DISCOVERY_ADDRESS = ("255.255.255.255", 10111)
DISCOVERY_INTERVAL = 3.0
PORT = 10110
INTERVAL = 0.1
MAX_CLIENTS = 8
WRITE_TIMEOUT = 5.0
POSITION = "sim/flightmodel/position/"
FIELDS = ("latitude", "longitude", "elevation", "groundspeed", "hpath", "true_psi",
          "mag_psi", "vh_ind_fpm")
RANGE_ERROR_M = 5.0  # Simulated receiver range error, not a measured uncertainty.
SPEED_ERROR_MPS = 0.1  # Simulated 1-sigma horizontal velocity component error.


def log(message):
    xp.log(f"XP2NMEA {message}")
    xp.log()  # Flush connection events for live inspection in XPPython3Log.txt.


def sentence(body):
    checksum = 0
    for byte in body.encode("ascii"):
        checksum ^= byte
    return f"${body}*{checksum:02X}\r\n"


def dilution(directions):
    # Eliminate receiver clock bias by centering the local ENU unit vectors.
    # Diagonal of the inverse normal matrix gives the three position variances.
    axes = []
    for axis in zip(*directions):
        mean = sum(axis) / len(axis)
        axes.append([v - mean for v in axis])
    east, north, up = axes

    def dot(a, b):
        return sum(x * y for x, y in zip(a, b))

    a, b, c = dot(east, east), dot(east, north), dot(east, up)
    d, e, f = dot(north, north), dot(north, up), dot(up, up)
    det = a * (d*f - e*e) - b * (b*f - c*e) + c * (b*e - c*d)
    if det <= 1e-10:
        return None
    return math.sqrt((d*f - e*e + a*f - c*c) / det), math.sqrt((a*d - b*b) / det)


@lru_cache(maxsize=1)
def simulated_sky(calendar, hms, lat, lon, altitude):
    # Nominal GLONASS constellation, not live ephemerides. Arbitrary initial
    # phase at 2000-01-01 UTC. Quantize only this model, never the aircraft fix.
    day = date(2000 + int(calendar[4:]), int(calendar[2:4]), int(calendar[:2]))
    t = (day - date(2000, 1, 1)).days * 86400 + int(hms[:2])*3600 + int(hms[2:4])*60 + int(hms[4:])
    phase = math.tau * (t % 40545) / 40545
    rotation = math.tau * (t % 86164.09) / 86164.09
    inc = math.radians(64.8)
    phi = math.radians(lat)
    sin_lat, cos_lat = math.sin(phi), math.cos(phi)
    visible = []
    for plane in range(3):
        node = math.radians(120 * plane - lon) - rotation
        for slot in range(8):
            u = phase + math.radians(45 * slot + 15 * plane)
            x, y, z = math.cos(u), math.sin(u) * math.cos(inc), math.sin(u) * math.sin(inc)
            radial = x * math.cos(node) - y * math.sin(node)
            east = x * math.sin(node) + y * math.cos(node)
            north = z * cos_lat - radial * sin_lat
            up = radial * cos_lat + z * sin_lat - (6371000 + altitude) / 25510000
            if up <= 0:
                continue
            length = math.hypot(east, north, up)
            direction = (east / length, north / length, up / length)
            elevation = math.degrees(math.atan2(up, math.hypot(east, north)))
            azimuth = round(math.degrees(math.atan2(east, north))) % 360
            signal = round(24 + 24 * direction[2])
            visible.append((elevation, 65 + plane * 8 + slot, azimuth, signal, direction))
    # GSA carries up to 12 IDs. Prefer high elevations; keep page order stable.
    selected = sorted(sorted(visible, reverse=True)[:12], key=lambda sat: sat[1])
    if len(selected) < 4:
        return None
    dop = dilution([sat[4] for sat in selected])
    if dop is None:
        return None
    hdop, vdop = dop
    pdop = math.hypot(hdop, vdop)
    count = len(selected)
    ids = ",".join([str(s[1]) for s in selected] + [""] * (12 - count))
    lines = [f"GLGSA,A,3,{ids},{pdop:.1f},{hdop:.1f},{vdop:.1f}"]
    pages = (count + 3) // 4
    for i in range(0, count, 4):
        entries = ",".join(f"{prn},{round(el):02d},{az:03d},{snr}"
                           for el, prn, az, snr, _ in selected[i:i+4])
        lines.append(f"GLGSV,{pages},{i//4 + 1},{count:02d},{entries}")
    return count, hdop, vdop, pdop, "".join(map(sentence, lines)).encode("ascii")


def coordinate(value, width, hemispheres):
    # Round before splitting degrees so minutes never become 60.0000.
    degrees, minutes = divmod(round(abs(value) * 600000), 600000)
    return f"{degrees:0{width}d}{minutes / 10000:07.4f},{hemispheres[value < 0]}"


def angle(degrees):
    return f"{round(degrees, 1) % 360:05.1f}"


def utc_stamp(seconds):
    if not 0 <= seconds < 86400:
        return None
    # Round the float DataRef once, without advancing the date before midnight.
    whole, hundredths = divmod(min(round(seconds * 100), 8639999), 100)
    hours, remainder = divmod(whole, 3600)
    minutes, seconds = divmod(remainder, 60)
    return f"{hours:02d}{minutes:02d}{seconds:02d}.{hundredths:02d}"


def rmc_date(year, month, day, utc_seconds, local_seconds=None, longitude=0.0):
    # Before X-Plane 12.4.1 only the local calendar was available.
    try:
        calendar = date(year, month, day)
    except ValueError:
        return None
    if local_seconds is not None:
        if not 0 <= local_seconds < 86400:
            return None
        # Choose the day whose UTC offset is closest to the aircraft's time zone.
        delta = local_seconds - utc_seconds
        if delta < -43200 or (delta == -43200 and longitude > 0):
            calendar -= timedelta(days=1)
        elif delta > 43200 or (delta == 43200 and longitude < 0):
            calendar += timedelta(days=1)
    return calendar.strftime("%d%m%y")


def nmea(stamp, calendar_date, lat, lon, altitude, speed, track, heading, magnetic_heading, vsi_fpm,
         *, ellipsoid=None):
    if not all(map(math.isfinite, (lat, lon, altitude, speed, track, heading,
                                   magnetic_heading, vsi_fpm))):
        return b""
    if abs(lat) > 90 or abs(lon) > 180 or speed < 0:
        return b""

    sky = simulated_sky(calendar_date, stamp[:6], round(lat, 2), round(lon, 2), round(altitude, -2))
    if sky is None:
        return b""
    count, hdop, vdop, pdop, satellites = sky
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
    # Keep the untimed Garmin sentences inside their RMC/GGA pair.
    lines = [
        f"GLRMC,{stamp},A,{pos},{knots:.1f},{course},{calendar_date},{abs(variation):.2f},{direction}",
        f"PGRMV,{east:.2f},{north:.2f},{up:.2f}",
        f"PGRME,{hdop * RANGE_ERROR_M:.1f},M,{vdop * RANGE_ERROR_M:.1f},M,{pdop * RANGE_ERROR_M:.1f},M",
    ]
    geoid = ""
    if ellipsoid is not None:
        separation = ellipsoid - altitude
        if math.isfinite(separation) and abs(separation) < 200:
            geoid = f"{separation:.2f}"
            # Trimble GGK uses MMDDYY, unlike RMC.
            mdy = calendar_date[2:4] + calendar_date[:2] + calendar_date[4:]
            lines.append(f"PTNL,GGK,{stamp},{mdy},{pos},1,{count:02d},{pdop:.1f},EHT{ellipsoid:.2f},M")
    # Native simulator values and display units. Keep these after the Garmin
    # and Trimble fields so older clients have already captured those fields.
    # A fixed transverse velocity error subtends a wider angle at low speed.
    track_error = f"{math.degrees(math.atan2(SPEED_ERROR_MPS, speed)):.3f}" if course else ""
    lines.extend([
        f"PXPNV,{stamp},{lat:.8f},{lon:.8f},{speed:.4f},{SPEED_ERROR_MPS:.2f},{track_error}",
        f"PXPND,{stamp},{speed * 3.6:.3f},{altitude / 0.3048:.2f},{vsi_fpm:.2f}",
        f"GLGGA,{stamp},{pos},1,{count:02d},{hdop:.1f},{altitude:.2f},M,{geoid},M,,",
        f"GLGLL,{pos},{stamp},A",
        f"GLVTG,{course},T,{magnetic_course},M,{knots:.1f},N,{speed * 3.6:.1f},K",
        f"GPHDT,{angle(heading)},T",
        f"GPHDM,{angle(magnetic_heading)},M",
        f"PGRMZ,{altitude / 0.3048:.0f},f,3",
    ])
    return "".join(map(sentence, lines)).encode("ascii") + satellites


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
        self.ellipsoid_ref = xp.findDataRef("sim/flightmodel2/position/ellipsoid_height")
        if self.ellipsoid_ref is None:
            log("No ellipsoid_height DataRef; sending MSL only")
        self.refs = {key: xp.findDataRef(POSITION + key) for key in FIELDS}
        self.refs["paused"] = xp.findDataRef("sim/time/paused")
        self.refs["zulu_time_sec"] = xp.findDataRef("sim/time/zulu_time_sec")
        clock = "sim/cockpit2/clock_timer/"
        self.refs["day"] = xp.findDataRef(clock + "zulu_day")
        self.refs["month"] = xp.findDataRef(clock + "zulu_month")
        if self.refs["day"] is None or self.refs["month"] is None:
            self.refs["day"] = xp.findDataRef(clock + "current_day")
            self.refs["month"] = xp.findDataRef(clock + "current_month")
            self.refs["local_time_sec"] = xp.findDataRef("sim/time/local_time_sec")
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
        seconds = xp.getDataf(ref["zulu_time_sec"])
        stamp = utc_stamp(seconds)
        if stamp is None:
            return b"", " | Invalid simulator UTC"
        paused = xp.getDatai(ref["paused"])
        if not paused or self.fix is None:
            # X-Plane reports WGS84 height in feet but MSL elevation in metres.
            ellipsoid = (xp.getDatad(self.ellipsoid_ref) * 0.3048
                         if self.ellipsoid_ref is not None else None)
            self.fix = (xp.getDatad(ref["latitude"]), xp.getDatad(ref["longitude"]),
                        xp.getDatad(ref["elevation"]), xp.getDataf(ref["true_psi"]),
                        xp.getDataf(ref["mag_psi"]), ellipsoid)
        lat, lon, alt, heading, magnetic_heading, ellipsoid = self.fix
        local = xp.getDataf(ref["local_time_sec"]) if "local_time_sec" in ref else None
        calendar_date = rmc_date(datetime.now(timezone.utc).year, xp.getDatai(ref["month"]),
                                 xp.getDatai(ref["day"]), seconds, local, lon)
        if calendar_date is None:
            return b"", " | Invalid simulator date"
        speed = 0.0 if paused else xp.getDataf(ref["groundspeed"])
        track = 0.0 if paused else xp.getDataf(ref["hpath"])
        vsi_fpm = 0.0 if paused else xp.getDataf(ref["vh_ind_fpm"])
        data = nmea(stamp, calendar_date, lat, lon, alt, speed, track, heading, magnetic_heading,
                    vsi_fpm, ellipsoid=ellipsoid)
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
