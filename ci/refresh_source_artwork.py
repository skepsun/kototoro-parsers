"""Opt-in public favicon refresh. Consumes compiled catalog JSON, never runs parsers."""
import argparse
import io
import json
import socket
import tempfile
from concurrent.futures import ThreadPoolExecutor
from html.parser import HTMLParser
from http.client import HTTPException, HTTPSConnection
from pathlib import Path
from urllib.parse import urljoin, urlsplit

from source_artwork import icon_matches, public_address, source_hosts

HTML_LIMIT = 256 * 1024
IMAGE_LIMIT = 512 * 1024
MAX_SIDE = 512


class PublicHttps(HTTPSConnection):
    """Pin the checked address while preserving TLS verification for the hostname."""
    def __init__(self, host, address):
        super().__init__(host, timeout=4)
        self.address = address

    def connect(self):
        sock = socket.create_connection((self.address, self.port), self.timeout)
        try:
            self.sock = self._context.wrap_socket(sock, server_hostname=self.host)
        except BaseException:
            sock.close()
            raise


class IconLinks(HTMLParser):
    def __init__(self):
        super().__init__()
        self.links = []

    def handle_starttag(self, tag, attrs):
        if tag != "link":
            return
        attrs = dict(attrs)
        rel = set((attrs.get("rel") or "").lower().split())
        href = attrs.get("href")
        if href and rel.intersection({"icon", "apple-touch-icon", "apple-touch-icon-precomposed"}):
            self.links.append(href)


def icon_candidates(home, host, html):
    parser = IconLinks()
    parser.feed(html)
    found = {}
    for href in parser.links:
        try:
            candidate = urljoin(home, href)
            if icon_matches(candidate, host):
                found.setdefault(candidate, None)
        except ValueError:
            continue
    fallback = urljoin(home, "/favicon.ico")
    found.pop(fallback, None)
    return [*list(found)[:4], fallback]


def bounded_get(host, addresses, url, limit, accept, truncate=False):
    parts = urlsplit(url)
    for address in addresses:
        connection = PublicHttps(host, address)
        try:
            connection.request("GET", parts.path or "/", headers={
                "Accept": accept, "User-Agent": "Kototoro-Favicon-Index/1.0",
                "Accept-Encoding": "identity",
            })
            with connection.getresponse() as response:
                if response.status != 200 or response.headers.get("Content-Encoding", "identity").lower() != "identity":
                    return b""
                data = response.read(limit + 1)
                if truncate:
                    return data[:limit]
                return data if len(data) <= limit else b""
        except (OSError, HTTPException, ValueError):
            continue
        finally:
            connection.close()
    return b""


def is_icon(data):
    from PIL import Image
    try:
        with Image.open(io.BytesIO(data), formats=["PNG", "ICO", "WEBP", "JPEG"]) as img:
            if not (1 < img.width <= MAX_SIDE and 1 < img.height <= MAX_SIDE):
                return False
            img.load()
            return True
    except (OSError, ValueError, Image.DecompressionBombError):
        return False


def discover(host):
    try:
        addresses = socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)
        if not addresses or not all(public_address(entry[4][0]) for entry in addresses):
            return None
    except (OSError, ValueError):
        return None
    # Prefer IPv4 where available; try at most two checked addresses on transport failure.
    addresses = sorted({entry[4][0] for entry in addresses}, key=lambda ip: (":" in ip, ip))[:2]
    home = "https://" + host + "/"
    html = bounded_get(host, addresses, home, HTML_LIMIT, "text/html", truncate=True)
    for url in icon_candidates(home, host, html.decode("utf-8", errors="replace")):
        if is_icon(bounded_get(host, addresses, url, IMAGE_LIMIT, "image/png,image/x-icon,image/webp,image/jpeg")):
            return url
    return None


def eligible_hosts(catalog, root):
    by_key = source_hosts(root)
    return sorted({by_key[s["runtimeKey"]] for s in catalog
                   if s["contentType"] in {"MANGA", "NOVEL", "VIDEO"}
                   and not s.get("iconUrl") and s["runtimeKey"] in by_key})


def refresh(hosts, previous, probe=discover):
    with ThreadPoolExecutor(max_workers=6) as pool:
        results = pool.map(probe, hosts)
        return {host: url for host, current in zip(hosts, results)
                if (url := current or previous.get(host)) and icon_matches(url, host)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("catalog", type=Path, help="Single-package index matching this source checkout")
    parser.add_argument("--output", type=Path, default=Path(__file__).with_name("source_artwork.json"))
    args = parser.parse_args()
    package, = json.loads(args.catalog.read_text(encoding="utf-8"))
    if package["pkg"] != "org.skepsun.kototoro.parsers":
        raise ValueError("Expected the Kototoro Parsers index")
    # Strip previously generated results before selecting the set to recheck. Explicit metadata
    # stays authoritative at publication; rechecking its host here is harmless.
    sources = [{**source, "iconUrl": None} for source in package["sources"]]
    hosts = eligible_hosts(sources, Path(__file__).resolve().parents[1])
    if not hosts:
        raise ValueError("No matching public sources; check that the index matches the checkout")
    previous = json.loads(args.output.read_text(encoding="utf-8")) if args.output.exists() else {}
    results = refresh(hosts, previous)
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=args.output.parent, delete=False) as output:
        output.write(json.dumps(results, indent=2, sort_keys=True) + "\n")
    Path(output.name).replace(args.output)
    print(f"{len(results)}/{len(hosts)} distinct eligible domains have verified or last-good icons")


if __name__ == "__main__":
    main()
