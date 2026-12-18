package sample;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shows a greeting, plus two things that prove the application was not restarted by a reload:
 * the time this servlet was created and the number of requests it has served since. Below that,
 * a list that {@link Languages} fills on the first page load.
 */
@WebServlet("/hello")
public class HelloServlet extends HttpServlet {
    private final LocalTime started = LocalTime.now().truncatedTo(ChronoUnit.SECONDS);
    private final AtomicInteger requests = new AtomicInteger();
    private final Greeter greeter = new Greeter();

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String name = request.getParameter("name");
        if (name == null) name = "world";

        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().println(greeter.greet(name));
        response.getWriter().println();
        response.getWriter().println("Servlet started at " + started + ", request number " + requests.incrementAndGet());

        List<String> greetings = Languages.greetings();
        response.getWriter().println("Greetings " + greetings + ", loaded at " + Languages.loaded());
    }
}
