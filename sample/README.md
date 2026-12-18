# HotBrew sample application

A tiny web application for trying HotBrew on Tomcat in Docker. You need Docker, Java 17 or newer
and Maven.

## Start it

Run these from the repository root:

```
mvn package -DskipTests              # 1. builds the agent jar
mvn -f sample/pom.xml package        # 2. builds this sample
cd sample
docker compose up                    # 3. starts Tomcat with the agent
```

Wait for this line in the output:

```
[HotBrew] Watching /usr/local/tomcat/webapps/sample/WEB-INF/classes
```

Then open http://localhost:8080/sample/hello. You see:

```
Hello world!

Servlet started at 16:08:06, request number 1
Greetings [Hello, Hallo, Bonjour], loaded at 16:08:06
```

Refresh a few times. The request number counts up. Keep an eye on that line: after a reload the
start time stays the same and the counter keeps counting, which shows that nothing was restarted.

Leave `docker compose up` running, and use a second terminal in the `sample` folder for the
steps below.

## Try 1: change some code

In `src/main/java/sample/Greeter.java`, change the text:

```java
        return "Hi there, " + name + "!";
```

Compile:

```
mvn compile
```

The Docker terminal prints `[HotBrew] Reloaded 1 class in ... ms`. Refresh the page: it says
`Hi there, world!`, and the counter went on counting.

## Try 2: add a method and a field

A normal JVM refuses this kind of change without a restart. Replace the body of the `Greeter`
class with:

```java
    private int greetings = 0;

    public String greet(String name) {
        return "Hi there, " + shout(name) + "! (greeting " + ++greetings + ")";
    }

    private String shout(String text) {
        return text.toUpperCase();
    }
```

Run `mvn compile` and refresh: `Hi there, WORLD! (greeting 1)`.

## Try 3: add a new servlet

Create `src/main/java/sample/TimeServlet.java`:

```java
package sample;

import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.time.LocalTime;

@WebServlet("/time")
public class TimeServlet extends HttpServlet {
    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().println("It is " + LocalTime.now());
    }
}
```

Run `mvn compile`. The Docker terminal prints `[HotBrew] Tomcat: registered TimeServlet, mapped /time`,
and http://localhost:8080/sample/time works.

## Try 4: reset a cache

Applications keep calculated results in maps and lists. A hot reload keeps all objects alive,
those collections too, so they still hold what the old code calculated. HotBrew can empty them
after a reload.

Open http://localhost:8080/sample/prices:

```
From the cache that is reset on reload:
  coffee  3.00  (calculated at 23:09:20)
  tea     2.50  (calculated at 23:09:20)
  cake    4.20  (calculated at 23:09:20)

From a cache that is never reset:
  coffee  3.00  (calculated at 23:09:20)
  tea     2.50  (calculated at 23:09:20)
  cake    4.20  (calculated at 23:09:20)
```

Refresh: the times stay the same, because the prices come out of two maps in `Prices.java`.

Now change the calculation in `src/main/java/sample/Prices.java` to add 10 percent:

```java
        int total = cents + cents / 10;
```

Run `mvn compile` and refresh:

```
From the cache that is reset on reload:
  coffee  3.30  (calculated at 23:09:25)
  tea     2.75  (calculated at 23:09:25)
  cake    4.62  (calculated at 23:09:25)

From a cache that is never reset:
  coffee  3.00  (calculated at 23:09:20)
  tea     2.50  (calculated at 23:09:20)
  cake    4.20  (calculated at 23:09:20)
```

The first block has new prices, the second still shows the old ones. The difference is this
method in `Prices.java`, which HotBrew calls after every reload:

```java
    @OnReload
    static void clearCache() {
        CACHE.clear();
    }
```

`@OnReload` is declared in the sample itself (`OnReload.java`): HotBrew recognises any annotation
with that name, so your application needs no HotBrew dependency. The method has to be `static`,
and it has to exist when the class is first loaded: on a standard JVM, an `@OnReload` method you
add while the application runs is only picked up after a restart.

**Without touching the code.** HotBrew can also empty the static maps and collections of classes
you name. In `compose.yaml`, change the agent line to:

```yaml
      CATALINA_OPTS: "-javaagent:/hotbrew-agent.jar=resetLazy=true,reset=sample.Prices"
```

Restart with `docker compose up`, change the calculation again and compile. The Docker terminal
prints `[HotBrew] Cleared Prices [CACHE, NEVER_RESET]`, and both blocks show new prices. Several
classes are separated with `;`. With `resetStatics=true` instead, HotBrew empties the static
collections of whichever classes were just reloaded.

## Try 5: a collection filled on the first page load

The last line of the page comes from `src/main/java/sample/Languages.java`. Its list starts as
`null` and is filled the first time a page asks for it:

```java
    private static List<String> greetings;

    public static synchronized List<String> greetings() {
        if (greetings == null) {
            greetings = load();
            ...
```

A reload keeps all objects, so on its own it would keep the filled list too, and a change to
`load()` would never show. That is why `compose.yaml` starts the agent with a flag:

```
-javaagent:/hotbrew-agent.jar=resetLazy=true
```

With it, HotBrew sets every collection of this kind back to `null` after each reload. It finds
them on its own: static collections that start as `null` and are tested for `null`. Nothing
names `Languages`.

Add a line to `load()`:

```java
        list.add("Ciao");
```

Run `mvn compile`. The Docker terminal prints:

```
[HotBrew] Reloaded 1 class in ... ms
[HotBrew] Reset Languages [greetings]
[HotBrew] Reset 1 lazily filled collection in 1 class to null in ... ms
```

Refresh: the list includes `Ciao` and the "loaded at" time is new, while the servlet's start time
and request counter are the ones from before.

The reset covers all such collections after every reload, whichever class changed, so the list
is also loaded again after an edit to `Greeter`.

## Stop it

Press Ctrl+C in the Docker terminal, then `docker compose down`.

## If something does not work

- **`docker compose up` fails or the page gives 404:** steps 1 and 2 have to run before step 3,
  because the container mounts the files they build. If you started Docker first, run
  `docker compose down`, delete the `target` folders Docker created (they may belong to root:
  `sudo rm -rf target ../target`), and start again from step 1.
- **Nothing is reloaded after `mvn compile`:** on Windows, the repository has to be inside the
  WSL 2 file system, not on a drive such as `C:\`. See "Tomcat in Docker" in the main README.
- **Port 8080 is taken:** change `"127.0.0.1:8080:8080"` in `compose.yaml` to, for example, `"127.0.0.1:8081:8080"`
  and use that port in the browser.
- **You build from an IDE instead of Maven:** that works as long as the IDE writes its class
  files to `sample/target/classes`, which is the default for a Maven project.

## How it is wired

`compose.yaml` mounts three things into the official `tomcat:11.0-jdk21` image: the agent jar,
the exploded application (`target/sample`), and the compiler output (`target/classes`) on top of
the application's `WEB-INF/classes`. The agent is switched on with `CATALINA_OPTS`. Nothing in
the application itself knows about HotBrew.
