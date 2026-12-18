package sample;

import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * A collection that is filled on first use: the list is null until the first page load asks for
 * it. A reload keeps the filled list, so a change to {@link #load()} only shows once the field is
 * null again. The resetLazy flag in compose.yaml makes HotBrew do that after every reload.
 */
public class Languages {
    private static List<String> greetings;
    private static LocalTime loaded;

    /** The greetings, loaded on the first call. */
    public static synchronized List<String> greetings() {
        if (greetings == null) {
            greetings = load();
            loaded = LocalTime.now().truncatedTo(ChronoUnit.SECONDS);
        }
        return greetings;
    }

    /** When the list was last filled. */
    public static synchronized LocalTime loaded() {
        return loaded;
    }

    private static List<String> load() {
        List<String> list = new ArrayList<>();
        list.add("Hello");
        list.add("Hallo");
        list.add("Bonjour");
        list.add("Grüezi");
        return list;
    }
}
