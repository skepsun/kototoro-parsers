// Build-time only. Read the generated enum from the exact pre-D8 JAR that is about to ship.
// The classpath must include that build's runtime dependencies; no parsers are instantiated.
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.Base64;

class ExportSourceCatalog {
    public static void main(String[] args) throws Exception {
        Class<?> type = Class.forName(args[0]);
        var title = type.getMethod("getTitle");
        var locale = type.getMethod("getLocale");
        var contentType = type.getMethod("getContentType");
        var artwork = Class.forName(type.getPackageName() + ".ContentSourceArtwork").getMethod("links", String.class);
        var sources = type.getEnumConstants();
        if (sources == null || sources.length == 0) throw new IllegalStateException("Empty parser enum");
        Arrays.sort(sources, Comparator.comparing(value -> ((Enum<?>) value).name()));
        for (Object source : sources) {
            String key = ((Enum<?>) source).name();
            String name = (String) title.invoke(source);
            String lang = (String) locale.invoke(source);
            String kind = switch (((Enum<?>) contentType.invoke(source)).name()) {
                case "HENTAI" -> "HENTAI_MANGA";
                case "MANHWA", "MANHUA", "COMICS", "ONE_SHOT", "DOUJINSHI",
                     "IMAGE_SET", "ARTIST_CG", "GAME_CG", "OTHER" -> "MANGA";
                default -> ((Enum<?>) contentType.invoke(source)).name();
            };
            if (!key.matches("[A-Z0-9_]+") || name.isBlank()
                    || !Set.of("MANGA", "NOVEL", "VIDEO", "HENTAI_MANGA", "HENTAI_NOVEL", "HENTAI_VIDEO").contains(kind)) {
                throw new IllegalStateException("Invalid catalog entry: " + key + " (" + kind + ")");
            }
            String[] links = (String[]) artwork.invoke(null, key);
            if (links != null && kind.startsWith("HENTAI_")) {
                throw new IllegalStateException("No public catalog icon for adult source " + key);
            }
            System.out.println(String.join("\t", key, encode(name), encode(lang), kind,
                    links == null ? "" : encode(links[0]), links == null ? "" : encode(links[1])));
        }
    }

    private static String encode(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
