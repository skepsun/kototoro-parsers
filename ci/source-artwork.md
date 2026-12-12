# Source artwork in the plugin market

The normal release reads a reviewed, generated URL snapshot and never requests parser websites. The five explicit parser links take precedence. Other public sources receive a link only when the compiled catalog identifies the source and the current parser file still declares an unambiguous static favicon host or literal default host that matches a verified URL. A default-host change cannot silently reuse the previous domain's artwork. Adult sources, dynamic or unresolved domains and unverified assets are omitted.

To update the snapshot from a checkout matching a locally exported or released `index.min.json`, on a network that can resolve and reach the public source sites:

```sh
python3 -m pip install Pillow
python3 -B ci/refresh_source_artwork.py /path/to/index.min.json
python3 -B -m unittest discover -s ci
git diff -- ci/source_artwork.json
```

The opt-in refresh groups candidates by host, reads an anonymous HTTPS homepage for icon links and falls back to `/favicon.ico`. It does not follow redirects, load scripts, use account cookies, fetch manifests, or accept another origin. It only keeps bounded, decodable raster images from the same host. A transient failure retains the last verified URL; review known permanent removals separately. The snapshot contains URLs only, not downloaded images or rendered pages. Runtime `getFavicons()`, package install, and JAR verification are unchanged.
