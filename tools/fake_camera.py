#!/usr/bin/env python3
"""A pretend Lumix, for trying the app without a camera.

    python3 fake_camera.py            then enter  <laptop ip>:8080  in the app
    python3 fake_camera.py --empty    the same with an empty card

It copies what a real GX800 did in a probe: files arrive at 1.8 MB/s, and the file server
closes, even in the middle of a file, when nobody has asked for the status for 10 seconds.
It asks for approval like a real camera: "still waiting" three times, then yes.
Press Ctrl+C to play "camera switched off".
"""
import html
import re
import socket
import struct
import sys
import threading
import time
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

TOTAL = 0 if "--empty" in sys.argv else 95
SPEED = 1_800_000
PATIENCE = 10

asked = {}
mode = "rec"
last_heard = time.time()
files_open = False
streaming = threading.Event()
exposure = {"focal": 925, "shtrspeed": 755}
drive = "normal"
bursting = False
box = None  # what the camera draws over the picture: (x, y, half its size, kind, colour)
WHITE, GREEN = b"\xff\xff\xff", b"\0\xff\0"
geotagging = 0

# The menus and the frame header are the ones a real GX800 sent.
HERE = Path(__file__).parent
MENUS = HERE.parent / "core/src/test/resources"
allmenu = (MENUS / "gx800-allmenu.xml").read_text()
curmenu = (MENUS / "gx800-curmenu.xml").read_text()
FRAMES = [p.read_bytes() for p in sorted((HERE / "frames").glob("*.jpg"))]
HEADER = bytes.fromhex(
    "3c6401000000000000020000a1b2c30021ffffffffffffffffffffffffff0092000a000a0001feffffff01010040ba000900"
    "0100039d0100039d01000e000100fa00010002f3010000010100000101000001010000000c00ff012a4d0200000700010000"
    "001b000501000401000800000000000002000000010000010f00001d020000000000000000ff000000000000000000000000"
    "00000000000000000000000000000000000000000000010000000100"
)


def xml(inner):
    return f'<?xml version="1.0" encoding="UTF-8"?>\n<camrply><result>ok</result>{inner}</camrply>'


def picture(number, width=160, height=120):
    """A small PNG in a colour that depends on the photo number."""
    r, g, b = (number * 53) % 256, (number * 97) % 256, (number * 151) % 256
    rows = b"".join(
        b"\0" + b"".join(bytes(((r + x) % 256, (g + y) % 256, b)) for x in range(width)) for y in range(height))

    def part(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    return (b"\x89PNG\r\n\x1a\n" + part(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
            + part(b"IDAT", zlib.compress(rows)) + part(b"IEND", b""))


def setting(kind, value, value2=None):
    """Applies a setting and updates the "chosen now" part of the menu, like the real camera."""
    global curmenu, drive
    if kind in ("focal", "shtrspeed"):
        exposure[kind] = int(value.split("/")[0])
        return
    if kind == "drivemode":
        drive = value
    if value == "color_temp" and value2:
        if not re.search(r'whitebalance" enable="yes" value="color_temp"', curmenu):
            return  # says ok but does nothing, because no temperature was chosen yet
        curmenu = re.sub(r'(whitebalance_color_temp" [^>]*option2=")[^"]*', rf"\g<1>{value2}", curmenu)
    group = {"iso": "sensitivity", "exposure": "exposure3", "lightmetering": "lightmet"}.get(kind, kind)
    curmenu = re.sub(rf'(id="menu_item_id_{group}" enable="yes"[^>]*? value=")[^"]*', rf"\g<1>{value}", curmenu)


def control(q):
    """Touching the picture, the focus magnifier, and writing GPS positions."""
    global box, geotagging
    kind, value, value2 = q.get("type"), q.get("value"), q.get("value2")
    if kind == "touch" or (kind == "touch_trace" and value == "stop"):
        x, y = (int(v) for v in (value if kind == "touch" else value2).split("/"))
        # A touch moves the box, but only Touch AF also focuses there.
        sharp = kind == "touch" and re.search(r'afmode" enable="yes" value="touch_af"', curmenu)
        box = (x, y, 60, 1, GREEN if sharp else WHITE)
    if kind == "asst_disp":
        box = (*box[:2], 100, 6, WHITE) if value == "full" and box else None
    if kind == "add_location_data":
        geotagging = 1 if value == "start" else 0


def shoot():
    """In burst mode it goes on until capture_cancel, about six photos a second."""
    global TOTAL, bursting
    TOTAL += 1
    bursting = drive == "burst"
    while bursting:
        time.sleep(1 / 6)
        TOTAL += bursting


def stream(ip, port):
    out = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    number = 0
    while streaming.is_set():
        header = bytearray(HEADER)
        header[56:58] = exposure["focal"].to_bytes(2, "big")
        header[68:70] = (exposure["shtrspeed"] & 0xFFFF).to_bytes(2, "big")
        if box:
            x, y, half, kind, colour = box
            edges = struct.pack(">4h", *(min(max(v, 0), 1000) for v in (x - half, y - half, x + half, y + half)))
            size = 12 if header[46] == 0xFF else 16
            header[47] = 1
            header[48:48] = (edges + colour + bytes((kind,))).ljust(size, b"\0")
            header[30:32] = (int.from_bytes(header[30:32], "big") + size).to_bytes(2, "big")
        out.sendto(bytes(header) + FRAMES[number // 3 % len(FRAMES)], (ip, port))
        number += 1
        time.sleep(1 / 29)


def server_is_open():
    return files_open and time.time() - last_heard < PATIENCE


class Camera(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def reply(self, body, code=200):
        data = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", "text/xml")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(data)
        self.close_connection = True

    def send_file(self, name):
        if not server_is_open():
            return self.reply("", 404)
        number = int(name[2:9])
        if name.startswith("DO"):
            size = 19_570_688 if name.endswith("RW2") else 30_000_000 if name.endswith("MP4") else 6_868_480
            data = memoryview(bytes([number % 256]) * size)
        else:
            data = picture(number)
        wanted = self.headers.get("Range")
        start = int(wanted.split("=")[1].split("-")[0]) if wanted else 0
        self.send_response(206 if wanted else 200)
        self.send_header("Transfer-Encoding", "chunked")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("X-FILE_SIZE", str(len(data)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        for at in range(start, len(data), 65536):
            if not server_is_open():
                print(time.strftime("%H:%M:%S"), f"nobody checked in, hanging up on {name} at byte {at}")
                return
            chunk = data[at:at + 65536]
            self.wfile.write(f"{len(chunk):x}\r\n".encode() + chunk + b"\r\n")
            time.sleep(len(chunk) / SPEED)
        self.wfile.write(b"0\r\n\r\n")

    def do_GET(self):
        global mode, last_heard, files_open, bursting, geotagging
        url = urlparse(self.path)
        if url.path[:3] in ("/DO", "/DL", "/DT"):
            return self.send_file(url.path[1:])
        if last_heard and time.time() - last_heard > PATIENCE:
            files_open = False  # stays shut until the app switches to playback again
        last_heard = time.time()
        q = {k: v[0] for k, v in parse_qs(url.query).items()}
        what = q.get("mode")
        if what == "accctrl":
            key = q.get("value")
            asked[key] = asked.get(key, 0) + 1
            if asked[key] <= 3:
                return self.reply("ok_under_research_no_msg,,remote,encrypted")
            return self.reply("ok,GX800-FAKE01,remote,encrypted")
        if what == "getstate":
            shots = "<remaincapacity>412</remaincapacity><rec>off</rec>" if mode == "rec" else "<play>stop</play>"
            return self.reply(xml(f"<state><batt>2/3</batt><cammode>{mode}</cammode>{shots}</state>"))
        if what == "getinfo":
            answers = {"allmenu": allmenu, "curmenu": curmenu,
                       "lens": "ok,2304/256,925/256,3584/256,-1536/256,0,off,32,12,on,128/1024,on"}
            return self.reply(answers.get(q.get("type"), xml("")))
        if what == "setsetting":
            setting(q["type"], q["value"], q.get("value2"))
        if what == "camctrl":
            control(q)
        if what == "getprogress":
            geotagging += 1
            state = "finish" if geotagging > 4 else "running"
            return self.reply(xml(f"<state>{state}</state><progress>{(geotagging - 1) * 25}</progress>"))
        if what == "camcmd" and q.get("value") == "capture":
            threading.Thread(target=shoot, daemon=True).start()
        if what == "camcmd" and q.get("value") == "capture_cancel":
            bursting = False
        if what == "camcmd" and q.get("value") in ("recmode", "playmode"):
            mode = q["value"][:-4]
            files_open = mode == "play"
        if what == "startstream":
            streaming.set()
            threading.Thread(target=stream, args=(self.client_address[0], int(q["value"])), daemon=True).start()
        if what == "stopstream":
            streaming.clear()
        self.reply(xml(""))

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if "senddata" in self.path:
            track = body.split(b"\r\n\r\n", 1)[1].rsplit(b"--xyzxyz--", 1)[0]
            points = struct.unpack("<II", track[:8])[1]
            print(f"got a GPS track with {points} points, {'complete' if len(track) == 8 + 16 * points else 'BROKEN'}")
            return self.reply(xml(""))
        body = body.decode()
        if TOTAL == 0:
            return self.reply("<s:Envelope><s:Body><s:Fault><faultstring>UPnPError</faultstring></s:Fault></s:Body></s:Envelope>", 500)
        start, count = (int(body.split(f"<{tag}>")[1].split("<")[0]) for tag in ("StartingIndex", "RequestedCount"))
        base = f"http://{self.connection.getsockname()[0]}:50001"
        items = ""
        for i in range(start, min(start + count, TOTAL)):
            n = 1000001 + i
            versions = [("CAM_RAW_JPG", f"DO{n}.JPG"), ("CAM_TN", f"DT{n}.JPG"),
                        ("CAM_LRGTN", f"DL{n}.JPG"), ("CAM_RAW", f"DO{n}.RW2")]
            if i % 7 == 3:  # every seventh shot is a video
                versions = [("CAM_TN", f"DT{n}.JPG"), ("CAM_AVC_MP4_HP_1080_25P_AAC", f"DO{n}.MP4")]
            items += f'<item id="{n}" parentID="0" restricted="0">' + "".join(
                f'<res protocolInfo="http-get:*:image/jpeg;PANASONIC.COM_PN={kind}">{base}/{name}</res>'
                for kind, name in versions) + "</item>"
        didl = f'<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">{items}</DIDL-Lite>'
        self.reply('<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>'
                   '<u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">'
                   f"<Result>{html.escape(didl)}</Result><TotalMatches>{TOTAL}</TotalMatches>"
                   "</u:BrowseResponse></s:Body></s:Envelope>")

    def log_message(self, fmt, *args):
        print(time.strftime("%H:%M:%S"), self.client_address[0], self.path)


if __name__ == "__main__":
    for port in (60606, 50001):
        threading.Thread(target=ThreadingHTTPServer(("", port), Camera).serve_forever, daemon=True).start()
    print("Fake camera on port 8080")
    try:
        ThreadingHTTPServer(("", 8080), Camera).serve_forever()
    except KeyboardInterrupt:
        print("\nCamera off")
