#!/usr/bin/env python3
"""Ask a Lumix camera what it can do, and write the answers to a text file.

    python3 probe.py                 camera's own WiFi (192.168.54.1)
    python3 probe.py 192.168.1.50    camera joined to your home WiFi

It never takes a photo, deletes anything or changes a setting. It does switch the
camera between playback and recording mode. The report holds no image data, and the
camera's hardware address is blanked out. Only the standard library is needed.
"""
import html
import http.client
import re
import socket
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

HOST = sys.argv[1] if len(sys.argv) > 1 else "192.168.54.1"
CGI_PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 80  # only the fake camera needs this
UPNP_PORT = 60606
VIDEO_PORT = 49199
CLIENT_ID = "4D454930-0100-1000-8001-0A1B2C3D4E5F"

report = []
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def clean(text):
    # The last 12 digits of a UPnP id are the camera's hardware address, and the 6 digits after
    # its name (GX800-A1B2C3) are the second half of it.
    text = re.sub(r"(4D454930-0100-1000-8[0-9A-F]{3}-)[0-9A-F]{12}", r"\1XXXXXXXXXXXX", text, flags=re.I)
    return re.sub(r"\b([A-Z][A-Z0-9]+)-[0-9A-F]{6}\b", r"\1-XXXXXX", text)


def note(title, body=""):
    print(f"  {title}")
    report.append(f"### {title}\n{clean(str(body)).strip()}\n")


def cgi(query, timeout=5):
    with opener.open(f"http://{HOST}:{CGI_PORT}/cam.cgi?{query}", timeout=timeout) as r:
        return r.read().decode("utf-8", "replace").strip()


def ask(query):
    """Send one command and record the reply, whatever it is."""
    try:
        reply = cgi(query)
    except (OSError, http.client.HTTPException) as e:
        reply = f"FAILED: {e}"
    note(query, reply)
    return reply


def pair():
    name = urllib.parse.quote("Iris probe")
    query = f"mode=accctrl&type=req_acc&value={CLIENT_ID}&value2={name}"
    last, told = None, False
    deadline = time.time() + 90
    while time.time() < deadline:
        try:
            reply = cgi(query)
        except (OSError, http.client.HTTPException) as e:
            reply = f"FAILED: {e}"
        if reply != last:
            note("pairing", reply)
            last = reply
        if reply.startswith("ok_under_research"):
            if not told:
                print("  >>> Look at the camera and accept the connection.")
                told = True
        elif reply.startswith("ok") or "<result>ok<" in reply or "err_already_connected" in reply:
            return True
        time.sleep(1)
    return False


def browse(start, count):
    body = (
        '<?xml version="1.0" encoding="utf-8"?>'
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
        's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>'
        '<u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1" '
        'xmlns:pana="urn:schemas-panasonic-com:pana"><ObjectID>0</ObjectID>'
        "<BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter>"
        f"<StartingIndex>{start}</StartingIndex><RequestedCount>{count}</RequestedCount>"
        "<SortCriteria></SortCriteria><pana:X_FromCP>LumixLink2.0</pana:X_FromCP>"
        "</u:Browse></s:Body></s:Envelope>"
    )
    request = urllib.request.Request(
        f"http://{HOST}:{UPNP_PORT}/Server0/CDS_control",
        data=body.encode(),
        headers={
            "Content-Type": 'text/xml; charset="utf-8"',
            "SOAPACTION": '"urn:schemas-upnp-org:service:ContentDirectory:1#Browse"',
        },
    )
    with opener.open(request, timeout=20) as r:
        return html.unescape(r.read().decode("utf-8", "replace"))


def time_download(url):
    """Download a file, throw the bytes away, report size, speed and how it ended."""
    size, start, headers, ending = 0, time.time(), {}, "clean"
    try:
        with opener.open(url, timeout=15) as r:
            headers = dict(r.headers)
            while chunk := r.read(65536):
                size += len(chunk)
    except http.client.IncompleteRead as e:
        # The camera hung up without the usual "end of data" marker. That is not a network
        # error, so whether the file is complete can only be told from its size.
        size += len(e.partial)
        ending = "camera hung up without an end marker"
    except (OSError, ValueError, http.client.HTTPException) as e:
        ending = f"FAILED: {e!r}"
    took = max(time.time() - start, 0.001)
    promised = {k.lower(): v for k, v in headers.items()}
    promised = promised.get("x-file_size") or promised.get("content-length")
    speed = f"{size} of {promised or 'unknown'} bytes, {size / took / 1e6:.2f} MB/s, ending: {ending}"
    print(f"    {speed}")
    note(f"download {url}", f"{speed}\n{headers}")


def raw_request(url, title, version, extra=""):
    """Send a request by hand and record exactly how the camera frames its reply."""
    parts = urllib.parse.urlparse(url)
    request = f"GET {parts.path} HTTP/{version}\r\nHost: {parts.netloc}\r\n{extra}Connection: close\r\n\r\n"
    head, size, ending = b"", 0, "closed by camera"
    try:
        with socket.create_connection((parts.hostname, parts.port or 80), timeout=10) as s:
            s.sendall(request.encode())
            while b"\r\n\r\n" not in head and (data := s.recv(65536)):
                head += data
            head, _, body = head.partition(b"\r\n\r\n")
            size = len(body)
            while size < 60_000_000 and (data := s.recv(65536)):
                size += len(data)
    except OSError as e:
        ending = f"FAILED: {e!r}"
    note(title, f"{head.decode('latin-1')}\n\n{size} bytes after the headers, {ending}")


def check_in(stop):
    """The camera closes its file server when nobody asks for its status for a while."""
    while not stop.wait(2):
        try:
            cgi("mode=getstate")
        except (OSError, http.client.HTTPException) as e:
            note("check-in during download", f"FAILED: {e!r}")


def photos():
    try:
        first = browse(0, 3)
    except urllib.error.HTTPError as e:
        # A UPnP error comes as HTTP 500, with the real reason in the body.
        note("photo list", f"FAILED: {e}\n{e.read().decode('utf-8', 'replace')}")
        return
    except OSError as e:
        note("photo list", f"FAILED: {e}")
        return
    note("photo list, oldest 3", first)
    match = re.search(r"<TotalMatches>(\d+)<", first)
    total = int(match.group(1)) if match else 0
    if total == 0:
        return
    try:
        newest = browse(max(total - 3, 0), 3) if total > 3 else first
    except OSError as e:
        note("photo list, newest 3", f"FAILED: {e}")
        return
    note(f"photo list, newest 3 of {total}", newest)
    originals = re.findall(r"http://[^<\s\"]+/DO\w+\.JPG", newest, flags=re.I)
    if originals:
        time_download(originals[-1])
        # The list often leaves RAW files out, but they sit next to the JPEG.
        time_download(re.sub(r"\.JPG$", ".RW2", originals[-1], flags=re.I))
        # Can we avoid the odd ending, and can an interrupted download be resumed?
        raw_request(originals[-1], "JPEG over HTTP/1.0", "1.0")
        raw_request(originals[-1], "JPEG, first 1000 bytes only", "1.1", "Range: bytes=0-999\r\n")
    else:
        note("no original JPEG in the newest 3", "Fine if you shoot RAW only or the last files are videos.")


def live_view():
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
    try:
        sock.bind(("", VIDEO_PORT))
    except OSError as e:
        note("live view", f"FAILED: cannot listen on UDP {VIDEO_PORT}: {e}")
        return
    sock.settimeout(3)
    ask(f"mode=startstream&value={VIDEO_PORT}")
    sizes, header, start = [], None, time.time()
    try:
        while time.time() - start < 5:
            data, _ = sock.recvfrom(65535)
            jpeg = data.find(b"\xff\xd8\xff")
            if jpeg >= 0:
                sizes.append(len(data) - jpeg)
                header = header or data[:jpeg]
    except socket.timeout:
        pass
    took = time.time() - start
    if header:
        # Bytes 9 to 14 are the hardware address once more.
        header = header[:9] + b"\0" * 6 + header[15:]
    if sizes:
        note(
            "live view",
            f"{len(sizes)} frames in {took:.1f} s = {len(sizes) / took:.1f} fps, "
            f"average {sum(sizes) // len(sizes)} bytes\nheader {len(header)} bytes: {header.hex()}",
        )
    else:
        note("live view", "No frames. A laptop firewall often blocks this, so it may still work on the phone.")
    ask("mode=stopstream")
    sock.close()


def step(action, *args):
    """Run one part of the probe. Whatever goes wrong is recorded, and the rest still runs."""
    try:
        return action(*args)
    except Exception as e:
        note(f"{getattr(action, '__name__', action)} broke", f"FAILED: {e!r}")
        return None


def save():
    model = re.search(r"ok,([A-Z0-9]+)-", "\n".join(report))
    path = f"probe-{model.group(1) if model else 'unknown'}.txt"
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(report))
    print(f"\nSaved {path}")


def run():
    if not step(pair):
        print("\nThe camera did not let us in. Is it showing 'Remote Shooting & View',")
        print("and is this laptop on the camera's WiFi?")
        return
    step(ask, "mode=getstate")
    for info in ("capability", "allmenu", "curmenu", "lens"):
        step(ask, f"mode=getinfo&type={info}")
    step(ask, "mode=camcmd&value=playmode")
    time.sleep(1.5)
    stop = threading.Event()
    threading.Thread(target=check_in, args=(stop,), daemon=True).start()
    step(photos)
    stop.set()
    step(ask, "mode=camcmd&value=recmode")
    time.sleep(1.5)
    step(live_view)
    step(ask, "mode=getstate")


def main():
    print(f"Talking to {HOST} ...")
    try:
        run()
    finally:
        save()  # also after Ctrl+C, so nothing learned is lost


if __name__ == "__main__":
    main()
