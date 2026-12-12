"""Add non-executable site metadata for the JAR shipped with a legacy index."""
import base64
import hashlib
import json
import pathlib
import re
import sys

TYPES = {"MANGA", "NOVEL", "VIDEO", "HENTAI_MANGA", "HENTAI_NOVEL", "HENTAI_VIDEO"}


def main(index_path, jar_path, exports_path):
    index = pathlib.Path(index_path)
    entries = json.loads(index.read_text(encoding="utf-8"))
    if len(entries) != 1 or entries[0].get("apk") != pathlib.Path(jar_path).name:
        raise ValueError("Expected one indexed JAR matching the build artifact")
    seen = set()
    sources = []
    for line in pathlib.Path(exports_path).read_text(encoding="utf-8").splitlines():
        key, title, language, content_type, homepage, icon = line.split("\t")
        name = base64.b64decode(title, validate=True).decode("utf-8")
        lang = base64.b64decode(language, validate=True).decode("utf-8")
        if key in seen or not re.fullmatch(r"[A-Z0-9_]+", key) or not name.strip() or content_type not in TYPES:
            raise ValueError(f"Invalid or duplicate source: {key}")
        seen.add(key)
        source = {"runtimeKey": key, "name": name, "lang": lang, "contentType": content_type}
        if homepage and icon:
            source.update(baseUrl=base64.b64decode(homepage, validate=True).decode("utf-8"),
                          iconUrl=base64.b64decode(icon, validate=True).decode("utf-8"))
        sources.append(source)
    if not sources:
        raise ValueError("Refusing to publish an empty source catalog")
    entries[0]["sha256"] = hashlib.sha256(pathlib.Path(jar_path).read_bytes()).hexdigest()
    entries[0]["sources"] = sources
    encoded = json.dumps(entries, ensure_ascii=False, separators=(",", ":")) + "\n"
    tmp = index.with_suffix(".tmp")
    tmp.write_text(encoded, encoding="utf-8")
    tmp.replace(index)
    print(f"Indexed {len(sources)} site sources for {entries[0]['pkg']} {entries[0]['version']}")


if __name__ == "__main__":
    main(*sys.argv[1:])
