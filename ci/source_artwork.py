"""Conservative source artwork discovery. Import/publishing paths never use the network."""
import ipaddress
import re
from pathlib import Path
from urllib.parse import urlsplit

SITE_DIR = Path("src/main/kotlin/org/skepsun/kototoro/parsers/site")
HOST = re.compile(r"(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}")
ANNOTATION = re.compile(r'(?m)^[ \t]*@ContentSourceParser\(\s*(?:name\s*=\s*)?"([A-Z0-9_]+)"')
DOMAIN = re.compile(
    r'(?m)^\s*override\s+val\s+configKeyDomain(?:\s*:\s*ConfigKey\.Domain)?\s*=\s*'
    r'(?:org\.skepsun\.kototoro\.parsers\.config\.)?ConfigKey\.Domain\(\s*"([a-z0-9.-]+)"'
    r'\s*[,)]'
)
FAVICON_DOMAIN = re.compile(
    r'(?m)^\s*override\s+val\s+faviconDomain(?:\s*:\s*String)?\s*(?:get\(\)\s*)?=\s*'
    r'("[a-z0-9.-]+"|[A-Z][A-Z0-9_]+)[ \t]*(?://[^\n]*)?$'
)
LITERAL_CONSTANT = re.compile(r'(?m)^\s*private\s+const\s+val\s+([A-Z][A-Z0-9_]+)\s*=\s*"([a-z0-9.-]+)"[ \t]*$')
ICONS = {".png", ".ico", ".webp", ".jpg", ".jpeg"}


def source_hosts(root):
    """Only unambiguous literal defaults; compiled catalog is the authority for ID/type."""
    candidates = {}
    for path in sorted((root / SITE_DIR).rglob("*.kt")):
        kotlin = path.read_text(encoding="utf-8")
        keys = ANNOTATION.findall(kotlin)
        if len(keys) != 1:
            continue
        if re.search(r"\boverride\s+val\s+faviconDomain\b", kotlin):
            matches = FAVICON_DOMAIN.findall(kotlin)
            if len(matches) == 1 and not matches[0].startswith('"'):
                matches = [value for name, value in LITERAL_CONSTANT.findall(kotlin) if name == matches[0]]
            else:
                matches = [value.strip('"') for value in matches]
        else:
            matches = DOMAIN.findall(kotlin)
        if len(matches) == 1 and HOST.fullmatch(matches[0]):
            candidates.setdefault(keys[0], []).append(matches[0])
    return {key: hosts[0] for key, hosts in candidates.items() if len(hosts) == 1}


def icon_matches(url, host):
    if (not isinstance(url, str) or not url.isascii() or len(url) > 1024
            or any(ord(char) <= 32 or char == "\\" for char in url)
            or "?" in url or "#" in url or not HOST.fullmatch(host)):
        return False
    try:
        parts = urlsplit(url)
        return (parts.scheme == "https" and parts.netloc == host
                and Path(parts.path).suffix.lower() in ICONS
                and not any(segment in {".", ".."} for segment in parts.path.split("/"))
                and "%" not in parts.path)
    except ValueError:
        return False


def public_address(address):
    ip = ipaddress.ip_address(address)
    return ip.is_global and not ip.is_multicast and not ip.is_reserved
