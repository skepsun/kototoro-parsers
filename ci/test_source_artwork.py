import base64
import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from attach_source_catalog import main
from refresh_source_artwork import bounded_get, eligible_hosts, icon_candidates, refresh
from source_artwork import SITE_DIR, icon_matches, public_address, source_hosts


class ArtworkTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / SITE_DIR).mkdir(parents=True)
        (self.root / "ci").mkdir()
        self.host = "read.example.com"
        self.icon = f"https://{self.host}/assets/icon.png"

    def parser(self, key, host, extra=""):
        (self.root / SITE_DIR / f"{key}.kt").write_text(
            f'@ContentSourceParser(name = "{key}", title = "Example")\n'
            f'class Example {{\n    override val configKeyDomain: ConfigKey.Domain = '
            f'ConfigKey.Domain(\n        "{host}", "mirror.example.com"\n    )\n{extra}\n}}\n',
            encoding="utf-8",
        )

    def test_only_unambiguous_literal_default(self):
        self.parser("SITE", self.host)
        self.parser("AMBIGUOUS", self.host, '@ContentSourceParser("OTHER", "Other")')
        self.parser("CUSTOM", self.host, "override val faviconDomain: String get() = something()")
        self.parser("STATIC_ART", "api.example.com",
                    'override val faviconDomain: String\n get() = SITE_HOST\n'
                    'private const val SITE_HOST = "www.example.com"')
        self.assertEqual(source_hosts(self.root), {"SITE": self.host, "STATIC_ART": "www.example.com"})

    def test_only_safe_same_origin_raster_candidates(self):
        html = """
        <link rel="icon" href="/special.svg">
        <link rel="icon" href="/special.png?token=x">
        <link rel="icon" href="https://other.example.com/elsewhere.png">
        <link rel="icon" href="../assets/icon.png">
        <link rel="apple-touch-icon" href="/favicon.ico">
        <link rel="shortcut icon" href="/assets/icon.png">
        """
        self.assertEqual(icon_candidates(f"https://{self.host}/", self.host, html),
                         [self.icon, f"https://{self.host}/favicon.ico"])
        for path in ["https://user@" + self.host + "/a.png",
                     f"https://{self.host}/%2e%2e/a.png", f"https://{self.host}/../a.png",
                     f"https://{self.host}:8443/a.png", f"http://{self.host}/a.png"]:
            self.assertFalse(icon_matches(path, self.host), path)

    def test_public_addresses_only(self):
        for ip in ["127.0.0.1", "10.0.0.1", "169.254.169.254", "::1", "224.0.0.1"]:
            self.assertFalse(public_address(ip), ip)
        self.assertTrue(public_address("1.1.1.1"))

    @patch("refresh_source_artwork.PublicHttps")
    def test_fetch_refuses_redirect_and_bounds_body(self, connection):
        response = Mock(status=302, headers={"Location": "https://other.example.com/icon.png"})
        request = connection.return_value
        stream = request.getresponse.return_value
        stream.__enter__.return_value = response
        self.assertEqual(bounded_get(self.host, ["1.1.1.1"], self.icon, 4, "image/png"), b"")
        request.request.assert_called_once()
        response.read.assert_not_called()
        request.close.assert_called_once()

        response.status = 200
        response.read.return_value = b"12345"
        self.assertEqual(bounded_get(self.host, ["1.1.1.1"], self.icon, 4, "image/png"), b"")
        response.read.assert_called_once_with(5)
        self.assertNotIn("Cookie", request.request.call_args.kwargs["headers"])

    def test_host_deduplication_and_last_good(self):
        self.parser("SITE_EN", self.host)
        self.parser("SITE_ZH", self.host)
        self.parser("ADULT", "adult.example.com")
        sources = [{"runtimeKey": key, "contentType": kind} for key, kind in
                   [("SITE_EN", "MANGA"), ("SITE_ZH", "MANGA"), ("ADULT", "HENTAI_MANGA")]]
        hosts = eligible_hosts(sources, self.root)
        self.assertEqual(hosts, [self.host])
        self.assertEqual(refresh(hosts, {self.host: self.icon}, lambda host: None), {self.host: self.icon})

    def test_publication_matches_runtime_key_and_current_host_without_network(self):
        for key in ["SITE", "EXPLICIT", "ADULT"]:
            self.parser(key, self.host)
        self.parser("MOVED", "new.example.com")
        (self.root / "ci/source_artwork.json").write_text(json.dumps({self.host: self.icon}), encoding="utf-8")
        index, jar, tsv = (self.root / name for name in ["index.min.json", "plugin.jar", "manifest.tsv"])
        index.write_text('[{"apk":"plugin.jar","pkg":"test","version":"1","nsfw":0}]', encoding="utf-8")
        jar.write_bytes(b"fake jar")
        encode = lambda text: base64.b64encode(text.encode()).decode()
        rows = [("SITE", "MANGA", "", ""), ("MOVED", "VIDEO", "", ""),
                ("ADULT", "HENTAI_MANGA", "", ""),
                ("EXPLICIT", "NOVEL", encode(f"https://{self.host}/"), encode(f"https://{self.host}/manual.ico"))]
        tsv.write_text("\n".join("\t".join((key, encode(key), encode("en"), kind, home, icon))
                                 for key, kind, home, icon in rows), encoding="utf-8")
        main(index, jar, tsv, root=self.root)
        package, = json.loads(index.read_text(encoding="utf-8"))
        self.assertEqual(package["sha256"], hashlib.sha256(b"fake jar").hexdigest())
        self.assertEqual(package["nsfw"], 0)
        self.assertEqual([s.get("iconUrl") for s in package["sources"]],
                         [self.icon, None, None, f"https://{self.host}/manual.ico"])


if __name__ == "__main__":
    unittest.main()
