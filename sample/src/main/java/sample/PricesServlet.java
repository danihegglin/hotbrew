package sample;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.LinkedHashMap;
import java.util.Map;

/** Shows the same prices from two caches: one that is reset after a reload and one that is not. */
@WebServlet("/prices")
public class PricesServlet extends HttpServlet {
    private static final Map<String, Integer> PRODUCTS = new LinkedHashMap<>();

    static {
        PRODUCTS.put("coffee", 300);
        PRODUCTS.put("tea", 250);
        PRODUCTS.put("cake", 420);
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("text/plain;charset=UTF-8");
        PrintWriter out = response.getWriter();

        out.println("From the cache that is reset on reload:");
        for (Map.Entry<String, Integer> p : PRODUCTS.entrySet()) {
            out.printf("  %-7s %s%n", p.getKey(), Prices.cached(p.getKey(), p.getValue()));
        }
        out.println();
        out.println("From a cache that is never reset:");
        for (Map.Entry<String, Integer> p : PRODUCTS.entrySet()) {
            out.printf("  %-7s %s%n", p.getKey(), Prices.cachedWithoutReset(p.getKey(), p.getValue()));
        }
    }
}
