package sample;

import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Prices are calculated once and then kept in a map, as applications do with anything expensive.
 * A hot reload keeps all objects alive, including such maps, so without a reset the page would go
 * on showing what the old code calculated.
 */
public class Prices {
    /** Emptied after every reload by {@link #clearCache()}. */
    private static final Map<String, String> CACHE = new ConcurrentHashMap<>();

    /** Never emptied, to show the difference. */
    private static final Map<String, String> NEVER_RESET = new ConcurrentHashMap<>();

    public static String cached(String product, int cents) {
        return CACHE.computeIfAbsent(product, p -> calculate(cents));
    }

    public static String cachedWithoutReset(String product, int cents) {
        return NEVER_RESET.computeIfAbsent(product, p -> calculate(cents));
    }

    /** Change this calculation, compile, and refresh /prices. */
    private static String calculate(int cents) {
        int total = cents;
        return String.format("%d.%02d  (calculated at %s)", total / 100, total % 100,
                LocalTime.now().truncatedTo(ChronoUnit.SECONDS));
    }

    /** HotBrew calls this after every reload, because of the annotation. */
    @OnReload
    static void clearCache() {
        CACHE.clear();
    }
}
