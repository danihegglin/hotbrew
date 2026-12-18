# HotBrew

Open source hot reloading for Java web applications on Tomcat, and for any other JVM application.
Edit code, compile, and the running application picks up the change in a few milliseconds:
no context reload, no redeploy, no restart, sessions intact. That includes changes the JVM
normally refuses: new methods, new fields, new lambdas, new servlets, new endpoints, new injected
dependencies.

HotBrew is a single Java agent (about 300 KB, no dependencies beyond a shaded ASM). It works on
any JDK 17+, with standalone and embedded Tomcat, and has built-in support for Spring, Hibernate
and Jackson. On JetBrains Runtime it switches to native redefinition.

```
[HotBrew] Watching /work/shop/target/shop-1.0/WEB-INF/classes
[HotBrew] Reloaded 1 class in 5.4 ms
[HotBrew] Tomcat: registered PriceServlet, mapped /price
```

## HotBrew on Tomcat

HotBrew works with standalone Tomcat and with embedded Tomcat (Spring Boot or your own launcher).
It replaces Tomcat's own context reload: classes change in place, the web application keeps
running, and sessions, the servlet context and open connections stay as they are.

To see it working before you set up your own project, run the [sample application](sample/README.md):
a small servlet application on Tomcat in Docker, with five things to try, including a cache reset.

### Standalone Tomcat, step by step

1. **Build the agent** (once): `mvn package -DskipTests` in this repository gives you
   `target/hotbrew-agent-0.1.0-SNAPSHOT.jar`. Copy it somewhere stable, for example
   `/home/you/tools/hotbrew-agent.jar`.

2. **Add the agent to Tomcat's JVM.** Create or edit `bin/setenv.sh` in the Tomcat directory:

   ```
   export CATALINA_OPTS="$CATALINA_OPTS -javaagent:/home/you/tools/hotbrew-agent.jar"
   ```

   On Windows, `bin\setenv.bat`:

   ```
   set "CATALINA_OPTS=%CATALINA_OPTS% -javaagent:C:\tools\hotbrew-agent.jar"
   ```

   Use `CATALINA_OPTS`, not `JAVA_OPTS`: `JAVA_OPTS` is also used by `shutdown.sh`, which would
   start a second agent for the short-lived stop command.

3. **Deploy the application as a directory, not as a `.war` file.** HotBrew watches class files
   on disk, and classes packed inside an archive can't change. Either copy the exploded
   application to `webapps/shop/`, or point a context at your build output in
   `conf/Catalina/localhost/shop.xml`:

   ```xml
   <Context docBase="/work/shop/target/shop-1.0" reloadable="false" />
   ```

   `mvn war:exploded` (or `mvn package`) produces that directory with Maven; with Gradle, a
   `Sync` task that copies `war` contents does the same.

4. **Leave `reloadable` off** (it is off by default). With `reloadable="true"` Tomcat restarts
   the whole web application on every class change, which is the slow thing HotBrew replaces.

5. **Start Tomcat** (`bin/catalina.sh run`). For each web application you see a line like:

   ```
   [HotBrew] Watching /work/shop/target/shop-1.0/WEB-INF/classes
   ```

   No `dirs` option is needed: HotBrew asks each web application's class loader where its
   classes are. Several applications in one Tomcat are all watched, each with its own classes.

6. **Edit and compile.** Whatever puts new class files into `WEB-INF/classes` triggers the
   reload, and the next request runs the new code:

   ```
   [HotBrew] Reloaded 1 class in 5.2 ms
   ```

If your build compiles to another directory first (for example `target/classes`) and only copies
into the exploded application when packaging, either copy after each compile or watch the compile
output as well: `-javaagent:hotbrew-agent.jar=dirs=/work/shop/target/classes`.

### From the IDE

**IntelliJ IDEA** (Tomcat run configuration): put the `-javaagent:` option into *VM options*,
deploy the *exploded* artifact (`shop:war exploded`), and set *On 'Update' action* and
*On frame deactivation* to *Update classes and resources*. IntelliJ then copies freshly compiled
classes into the exploded directory and HotBrew reloads them. Don't choose *Redeploy* or
*Restart server* there, those throw the running application away.

**Eclipse** (WTP server): add the option in the server's launch configuration under
*Arguments > VM arguments*, and in the server editor turn *Auto reloading* off for the module
(*Modules > Edit*), so that Tomcat doesn't restart the context on each change.

### Embedded Tomcat

With Spring Boot, or any application that starts Tomcat itself from class directories, there is
nothing Tomcat-specific to do: start the application with the agent as shown in
[Other ways to start](#using-hotbrew). If your own launcher mounts a web application directory, its
`WEB-INF/classes` is found the same way as on standalone Tomcat.

### What reloads on Tomcat

| Change | Result |
| --- | --- |
| Code in servlets, filters, listeners and any other class in `WEB-INF/classes` | Reloaded in place; existing servlet instances and sessions are kept |
| New methods, fields and classes | Work as everywhere else (see [What reloads](#what-reloads)) |
| New servlet class with `@WebServlet` | Registered and mapped, without a restart |
| Changed `urlPatterns` / `value` on `@WebServlet` | Old patterns unmapped, new ones mapped |
| JSP files | Recompiled by Tomcat itself, as always |

When a servlet is registered or re-mapped, HotBrew says so:

```
[HotBrew] Tomcat: registered PriceServlet, mapped /price
```

### Tomcat in Docker

HotBrew runs inside the container, in Tomcat's JVM, so two things have to get in there: the agent
jar and your freshly compiled classes. You keep compiling on your machine as usual. The examples
use the official `tomcat` image, where Tomcat lives in `/usr/local/tomcat`.

**With bind mounts** (the simplest setup). `compose.yaml`:

```yaml
services:
  tomcat:
    image: tomcat:11.0-jdk21
    ports:
      - "8080:8080"
    environment:
      CATALINA_OPTS: "-javaagent:/opt/hotbrew/hotbrew-agent.jar"
    volumes:
      - ./tools/hotbrew-agent.jar:/opt/hotbrew/hotbrew-agent.jar:ro
      - ./target/shop-1.0:/usr/local/tomcat/webapps/shop
```

The first volume brings the agent in, the second mounts the exploded application (the directory
that contains `WEB-INF`) where Tomcat deploys from. `CATALINA_OPTS` is picked up by the image's
start script, so no `setenv.sh` is needed. The same with plain `docker run`:

```
docker run --rm -p 8080:8080 \
  -e CATALINA_OPTS="-javaagent:/opt/hotbrew/hotbrew-agent.jar" \
  -v "$PWD/tools/hotbrew-agent.jar:/opt/hotbrew/hotbrew-agent.jar:ro" \
  -v "$PWD/target/shop-1.0:/usr/local/tomcat/webapps/shop" \
  tomcat:11.0-jdk21
```

Start it and check the container log (`docker compose logs -f tomcat`). The path is the one
inside the container:

```
[HotBrew] Watching /usr/local/tomcat/webapps/shop/WEB-INF/classes
```

Now compile on the host (IDE, `mvn compile war:exploded`, Gradle), and the log shows
`[HotBrew] Reloaded 1 class in ...`.

**Without bind mounts: Compose Watch.** If the application is copied into the image, let Compose
copy changed class files into the running container. `Dockerfile`:

```dockerfile
FROM tomcat:11.0-jdk21
COPY tools/hotbrew-agent.jar /opt/hotbrew/hotbrew-agent.jar
COPY target/shop-1.0/ /usr/local/tomcat/webapps/shop/
ENV CATALINA_OPTS="-javaagent:/opt/hotbrew/hotbrew-agent.jar"
```

`compose.yaml`:

```yaml
services:
  tomcat:
    build: .
    ports:
      - "8080:8080"
    develop:
      watch:
        - action: sync
          path: ./target/shop-1.0
          target: /usr/local/tomcat/webapps/shop
```

Run `docker compose up --build --watch`. Use the `sync` action only: `sync+restart` and `rebuild`
restart the container, which is exactly what HotBrew makes unnecessary.

**If nothing reloads**, the change notifications are not reaching the container. HotBrew relies
on the operating system reporting file changes, and with a bind mount that depends on how Docker
shares files with your machine:

| Host | Bind mounts |
| --- | --- |
| Linux (Docker Engine) | Work. |
| macOS (Docker Desktop) | Normally work with the default file sharing. |
| Windows (Docker Desktop, WSL 2) | Work only when the project is stored in the WSL 2 Linux file system (`\\wsl$\...`), not on a Windows drive such as `C:\`. Docker does not pass change notifications for Windows drives into Linux containers. |

Where bind mounts don't deliver notifications, use the Compose Watch setup above: it writes the
files inside the container, so the changes are always seen.

A few more points for containers:

- **Use the agent only in a development image or compose file**, not in the image you ship.
- **Mount the exploded directory, not a `.war` file**, and mount it under `webapps/` (or point a
  context `docBase` at wherever you mount it).
- **The image needs JDK 17 or newer** (for example `tomcat:11.0-jdk21`, `tomcat:10.1-jdk17`).
- If your build writes classes to another directory than the one Tomcat serves (see above), mount
  that directory too and name it with `dirs=`, using the path inside the container:
  `-javaagent:/opt/hotbrew/hotbrew-agent.jar=dirs=/work/classes`.

### Things to know

- **Servlet instances are kept**, so `init()` does not run again. State set up there (or cached
  in fields) stays until you clear it: see [Clearing caches after a reload](#clearing-caches-after-a-reload).
- **New `@WebFilter` and `@WebListener` classes and edits to `web.xml` are not applied.** Code
  changes inside existing filters and listeners are. For a new filter or a changed `web.xml`,
  restart the application once.
- **Classes in `WEB-INF/lib/*.jar` are not watched.** If you work on a library together with the
  application, put its class directory on the application's class path instead of the jar.
- **A field added to a servlet that already exists** gets the value of its initializer on a
  stock JVM. On JetBrains Runtime with enhanced redefinition it starts empty (`0`/`null`) on
  objects created before the reload, which is how that JVM feature works.
- Both `jakarta.servlet` and `javax.servlet` annotations are recognised. The automated test runs
  on Tomcat 11 with its real web application class loader; older Tomcat versions use the same
  code path but are not part of the test suite.

## Using HotBrew

### 1. Get the agent

```
git clone https://github.com/danihegglin/hotbrew && cd hotbrew
mvn package -DskipTests
# -> target/hotbrew-agent-0.1.0-SNAPSHOT.jar   (copy it wherever you like, e.g. ~/tools/hotbrew-agent.jar)
```

### 2. Start your application with it

Add one JVM option. HotBrew watches every class directory on the class path, so there is
normally nothing else to configure.

**Plain `java`**

```
java -javaagent:$HOME/tools/hotbrew-agent.jar -cp target/classes:lib/* com.example.App
```

**Maven**

```
# Spring Boot
mvn spring-boot:run -Dspring-boot.run.jvmArguments="-javaagent:$HOME/tools/hotbrew-agent.jar"

# exec plugin (exec:exec, since exec:java runs inside Maven's own JVM)
mvn exec:exec -Dexec.executable=java -Dexec.args="-javaagent:$HOME/tools/hotbrew-agent.jar -cp %classpath com.example.App"
```

**Gradle** (`build.gradle`; works for `run` and `bootRun`)

```groovy
tasks.withType(JavaExec).configureEach {
    jvmArgs "-javaagent:${System.getProperty('user.home')}/tools/hotbrew-agent.jar"
}
```

**IntelliJ IDEA**: Run > Edit Configurations > your application > Modify options > Add VM options:
`-javaagent:/home/you/tools/hotbrew-agent.jar`. **Eclipse / VS Code**: put the same option in the
launch configuration's VM arguments.

**Tomcat**: add the same option to `CATALINA_OPTS` and deploy the application as an exploded
directory. [HotBrew on Tomcat](#hotbrew-on-tomcat) above walks through it step by step.

Run from class directories, not from a packaged jar: classes inside a `.jar` or `.war` file
aren't watched (that is what the IDE, `spring-boot:run` and `bootRun` do anyway).

When it works you see, right after start:

```
[HotBrew] Watching [/work/shop/target/classes]
```

### 3. Edit, compile, done

HotBrew watches class files, not sources, so any compiler triggers a reload:

- **IntelliJ IDEA**: Build > Build Project (Ctrl+F9 / Cmd+F9). For reload-on-save turn on
  Settings > Build, Execution, Deployment > Compiler > "Build project automatically" and
  Settings > Advanced Settings > "Allow auto-make to start even if developed application is currently running".
- **Eclipse / VS Code**: automatic build is on by default, so saving a file is enough.
- **Maven**: `mvn compile` in a second terminal. **Gradle**: `./gradlew -t classes` recompiles on every save.

Each compile becomes one reload batch: HotBrew waits until writes go quiet, then applies every
changed class in a single atomic redefinition.

```
[HotBrew] Reloaded 3 classes in 7.2 ms
```

### 4. Optional: everything reloads on JetBrains Runtime

On a stock JDK a few kinds of change can't be applied (see the table below), and libraries that
discover fields and methods through reflection don't see members a reload added. Both limits go
away on [JetBrains Runtime](https://github.com/JetBrains/JetBrainsRuntime/releases) (the JDK that
ships with IntelliJ IDEA) with one extra flag:

```
/path/to/jbr/bin/java -XX:+AllowEnhancedClassRedefinition -javaagent:hotbrew-agent.jar ...
```

HotBrew notices the flag and hands new class files to the JVM as they are.

### Clearing caches after a reload

Hot reload keeps all objects alive, including maps and lists holding results the old code
computed. Three ways to reset them:

- **`@OnReload` methods** are called after every reload:

  ```java
  public class PriceCache {
      private static final Map<String, Price> CACHE = new ConcurrentHashMap<>();

      @OnReload
      static void clear() { CACHE.clear(); }
  }
  ```

  Static methods work in any application class; instance methods work on Spring singleton
  beans. The method takes no parameters, or a `Set<Class<?>>` of the classes just reloaded.
  Use `dev.hotbrew.api.OnReload` from the agent jar (scope `provided`), or declare your own
  annotation named `OnReload` with runtime retention: HotBrew goes by the name, so production
  code needs no HotBrew dependency.
- **`reset=com.example.PriceCache;com.example.Lookups`** empties the static maps and collections
  of the listed classes after every reload, without touching the code.
- **`resetStatics=true`** empties the static maps and collections of each class that was just
  reloaded.

Add **`resetTo=null`** to either of the last two to set the fields to `null` instead of emptying
them, for code that builds a collection on first use (`if (cache == null) cache = load();`).
`final` fields can't be set to `null` and are emptied as before.

### Resetting lazily filled collections

Many applications fill a collection the first time it is needed:

```java
private static List<Country> countries;

static List<Country> countries() {
    if (countries == null) countries = loadCountries();
    return countries;
}
```

After a change to `loadCountries()` the old list is still there. With **`resetLazy=true`**
HotBrew finds these fields itself and sets all of them back to `null` after every reload, so each
is loaded again on its next use:

```
[HotBrew] Reloaded 1 class in 5.4 ms
[HotBrew] Reset Countries [countries]
[HotBrew] Reset 1 lazily filled collection in 1 class to null in 0.8 ms
```

It needs no class names and no change to the code. It covers every loaded application class,
not only the ones just reloaded, because HotBrew cannot tell which lists depend on the code that
changed. If one of them is slow to load, name the classes to reset with `reset=` and
`resetTo=null` instead.

A field counts as lazily filled when it is a static, non-final `Map` or `Collection`, the static
initializer does not assign it, and code in its own class tests it for `null` (including the
double-checked locking form). Not covered: instance fields, fields with another declared type
(a holder object, an `Optional`), and on a stock JVM static fields that a reload added.

## What reloads on Tomcat

| Change | Result |
| --- | --- |
| Code in servlets, filters, listeners and any other class in `WEB-INF/classes` | Reloaded in place; existing servlet instances and sessions are kept |
| New methods, fields and classes | Work as everywhere else (see [What reloads](#what-reloads)) |
| New servlet class with `@WebServlet` | Registered and mapped, without a restart |
| Changed `urlPatterns` / `value` on `@WebServlet` | Old patterns unmapped, new ones mapped |
| JSP files | Recompiled by Tomcat itself, as always |

When a servlet is registered or re-mapped, HotBrew says so:

```
[HotBrew] Tomcat: registered PriceServlet, mapped /price
```

### Tomcat in Docker

HotBrew runs inside the container, in Tomcat's JVM, so two things have to get in there: the agent
jar and your freshly compiled classes. You keep compiling on your machine as usual. The examples
use the official `tomcat` image, where Tomcat lives in `/usr/local/tomcat`.

**With bind mounts** (the simplest setup). `compose.yaml`:

```yaml
services:
  tomcat:
    image: tomcat:11.0-jdk21
    ports:
      - "8080:8080"
    environment:
      CATALINA_OPTS: "-javaagent:/opt/hotbrew/hotbrew-agent.jar"
    volumes:
      - ./tools/hotbrew-agent.jar:/opt/hotbrew/hotbrew-agent.jar:ro
      - ./target/shop-1.0:/usr/local/tomcat/webapps/shop
```

The first volume brings the agent in, the second mounts the exploded application (the directory
that contains `WEB-INF`) where Tomcat deploys from. `CATALINA_OPTS` is picked up by the image's
start script, so no `setenv.sh` is needed. The same with plain `docker run`:

```
docker run --rm -p 8080:8080 \
  -e CATALINA_OPTS="-javaagent:/opt/hotbrew/hotbrew-agent.jar" \
  -v "$PWD/tools/hotbrew-agent.jar:/opt/hotbrew/hotbrew-agent.jar:ro" \
  -v "$PWD/target/shop-1.0:/usr/local/tomcat/webapps/shop" \
  tomcat:11.0-jdk21
```

Start it and check the container log (`docker compose logs -f tomcat`). The path is the one
inside the container:

```
[HotBrew] Watching /usr/local/tomcat/webapps/shop/WEB-INF/classes
```

Now compile on the host (IDE, `mvn compile war:exploded`, Gradle), and the log shows
`[HotBrew] Reloaded 1 class in ...`.

**Without bind mounts: Compose Watch.** If the application is copied into the image, let Compose
copy changed class files into the running container. `Dockerfile`:

```dockerfile
FROM tomcat:11.0-jdk21
COPY tools/hotbrew-agent.jar /opt/hotbrew/hotbrew-agent.jar
COPY target/shop-1.0/ /usr/local/tomcat/webapps/shop/
ENV CATALINA_OPTS="-javaagent:/opt/hotbrew/hotbrew-agent.jar"
```

`compose.yaml`:

```yaml
services:
  tomcat:
    build: .
    ports:
      - "8080:8080"
    develop:
      watch:
        - action: sync
          path: ./target/shop-1.0
          target: /usr/local/tomcat/webapps/shop
```

Run `docker compose up --build --watch`. Use the `sync` action only: `sync+restart` and `rebuild`
restart the container, which is exactly what HotBrew makes unnecessary.

**If nothing reloads**, the change notifications are not reaching the container. HotBrew relies
on the operating system reporting file changes, and with a bind mount that depends on how Docker
shares files with your machine:

| Host | Bind mounts |
| --- | --- |
| Linux (Docker Engine) | Work. |
| macOS (Docker Desktop) | Normally work with the default file sharing. |
| Windows (Docker Desktop, WSL 2) | Work only when the project is stored in the WSL 2 Linux file system (`\\wsl$\...`), not on a Windows drive such as `C:\`. Docker does not pass change notifications for Windows drives into Linux containers. |

Where bind mounts don't deliver notifications, use the Compose Watch setup above: it writes the
files inside the container, so the changes are always seen.

A few more points for containers:

- **Use the agent only in a development image or compose file**, not in the image you ship.
- **Mount the exploded directory, not a `.war` file**, and mount it under `webapps/` (or point a
  context `docBase` at wherever you mount it).
- **The image needs JDK 17 or newer** (for example `tomcat:11.0-jdk21`, `tomcat:10.1-jdk17`).
- If your build writes classes to another directory than the one Tomcat serves (see above), mount
  that directory too and name it with `dirs=`, using the path inside the container:
  `-javaagent:/opt/hotbrew/hotbrew-agent.jar=dirs=/work/classes`.

### Things to know

- **Servlet instances are kept**, so `init()` does not run again. State set up there (or cached
  in fields) stays until you clear it: see [Clearing caches after a reload](#clearing-caches-after-a-reload).
- **New `@WebFilter` and `@WebListener` classes and edits to `web.xml` are not applied.** Code
  changes inside existing filters and listeners are. For a new filter or a changed `web.xml`,
  restart the application once.
- **Classes in `WEB-INF/lib/*.jar` are not watched.** If you work on a library together with the
  application, put its class directory on the application's class path instead of the jar.
- **A field added to a servlet that already exists** gets the value of its initializer on a
  stock JVM. On JetBrains Runtime with enhanced redefinition it starts empty (`0`/`null`) on
  objects created before the reload, which is how that JVM feature works.
- Both `jakarta.servlet` and `javax.servlet` annotations are recognised. The automated test runs
  on Tomcat 11 with its real web application class loader; older Tomcat versions use the same
  code path but are not part of the test suite.

## Using HotBrew

### 1. Get the agent

```
git clone https://github.com/danihegglin/hotbrew && cd hotbrew
mvn package -DskipTests
# -> target/hotbrew-agent-0.1.0-SNAPSHOT.jar   (copy it wherever you like, e.g. ~/tools/hotbrew-agent.jar)
```

### 2. Start your application with it

Add one JVM option. HotBrew watches every class directory on the class path, so there is
normally nothing else to configure.

**Plain `java`**

```
java -javaagent:$HOME/tools/hotbrew-agent.jar -cp target/classes:lib/* com.example.App
```

**Maven**

```
# Spring Boot
mvn spring-boot:run -Dspring-boot.run.jvmArguments="-javaagent:$HOME/tools/hotbrew-agent.jar"

# exec plugin (exec:exec, since exec:java runs inside Maven's own JVM)
mvn exec:exec -Dexec.executable=java -Dexec.args="-javaagent:$HOME/tools/hotbrew-agent.jar -cp %classpath com.example.App"
```

**Gradle** (`build.gradle`; works for `run` and `bootRun`)

```groovy
tasks.withType(JavaExec).configureEach {
    jvmArgs "-javaagent:${System.getProperty('user.home')}/tools/hotbrew-agent.jar"
}
```

**IntelliJ IDEA**: Run > Edit Configurations > your application > Modify options > Add VM options:
`-javaagent:/home/you/tools/hotbrew-agent.jar`. **Eclipse / VS Code**: put the same option in the
launch configuration's VM arguments.

**Tomcat**: add the same option to `CATALINA_OPTS` and deploy the application as an exploded
directory. [HotBrew on Tomcat](#hotbrew-on-tomcat) above walks through it step by step.

Run from class directories, not from a packaged jar: classes inside a `.jar` or `.war` file
aren't watched (that is what the IDE, `spring-boot:run` and `bootRun` do anyway).

When it works you see, right after start:

```
[HotBrew] Watching [/work/shop/target/classes]
```

### 3. Edit, compile, done

HotBrew watches class files, not sources, so any compiler triggers a reload:

- **IntelliJ IDEA**: Build > Build Project (Ctrl+F9 / Cmd+F9). For reload-on-save turn on
  Settings > Build, Execution, Deployment > Compiler > "Build project automatically" and
  Settings > Advanced Settings > "Allow auto-make to start even if developed application is currently running".
- **Eclipse / VS Code**: automatic build is on by default, so saving a file is enough.
- **Maven**: `mvn compile` in a second terminal. **Gradle**: `./gradlew -t classes` recompiles on every save.

Each compile becomes one reload batch: HotBrew waits until writes go quiet, then applies every
changed class in a single atomic redefinition.

```
[HotBrew] Reloaded 3 classes in 7.2 ms
```

### 4. Optional: everything reloads on JetBrains Runtime

On a stock JDK a few kinds of change can't be applied (see the table below), and libraries that
discover fields and methods through reflection don't see members a reload added. Both limits go
away on [JetBrains Runtime](https://github.com/JetBrains/JetBrainsRuntime/releases) (the JDK that
ships with IntelliJ IDEA) with one extra flag:

```
/path/to/jbr/bin/java -XX:+AllowEnhancedClassRedefinition -javaagent:hotbrew-agent.jar ...
```

HotBrew notices the flag and hands new class files to the JVM as they are.

### Clearing caches after a reload

Hot reload keeps all objects alive, including maps and lists holding results the old code
computed. Three ways to reset them:

- **`@OnReload` methods** are called after every reload:

  ```java
  public class PriceCache {
      private static final Map<String, Price> CACHE = new ConcurrentHashMap<>();

      @OnReload
      static void clear() { CACHE.clear(); }
  }
  ```

  Static methods work in any application class; instance methods work on Spring singleton
  beans. The method takes no parameters, or a `Set<Class<?>>` of the classes just reloaded.
  Use `dev.hotbrew.api.OnReload` from the agent jar (scope `provided`), or declare your own
  annotation named `OnReload` with runtime retention: HotBrew goes by the name, so production
  code needs no HotBrew dependency.
- **`reset=com.example.PriceCache;com.example.Lookups`** empties the static maps and collections
  of the listed classes after every reload, without touching the code.
- **`resetStatics=true`** empties the static maps and collections of each class that was just
  reloaded.

Add **`resetTo=null`** to either of the last two to set the fields to `null` instead of emptying
them, for code that builds a collection on first use (`if (cache == null) cache = load();`).
`final` fields can't be set to `null` and are emptied as before.

### Resetting lazily filled collections

Many applications fill a collection the first time it is needed:

```java
private static List<Country> countries;

static List<Country> countries() {
    if (countries == null) countries = loadCountries();
    return countries;
}
```

After a change to `loadCountries()` the old list is still there. To have all such collections
loaded again, create a file named `hotbrew.reset` in any directory HotBrew watches:

```
touch target/classes/hotbrew.reset
```

```
[HotBrew] Reset Countries [countries]
[HotBrew] Reset 1 lazily filled collection in 1 class to null in 0.8 ms
```

HotBrew sets every lazily filled static map and collection in the application's classes back to
`null` and removes the file. It needs no configuration and no change to the code, and it does not
happen on ordinary reloads, so an expensive list is only loaded again when you ask.

A field counts as lazily filled when it is a static, non-final `Map` or `Collection`, the static
initializer does not assign it, and code in its own class tests it for `null` (including the
double-checked locking form). Not covered: instance fields, fields with another declared type
(a holder object, an `Optional`), and on a stock JVM static fields that a reload added.

## What reloads

| Change | Stock JDK 17+ | JetBrains Runtime with `-XX:+AllowEnhancedClassRedefinition` |
| --- | --- | --- |
| Method bodies, lambdas, constants | yes | yes |
| Add, remove methods (static, instance, private) | yes | yes |
| Add fields, with their initializers (also on objects that already exist) | yes | yes (existing objects and added static fields start at default values) |
| Add `toString` / `equals` / `hashCode` | yes | yes |
| Add an override that callers compiled earlier still reach | yes | yes |
| Add default methods to interfaces | yes | yes |
| New classes, new nested and anonymous classes | yes | yes |
| Change annotations | yes | yes |
| Add constructors | no | yes |
| Change superclass or implemented interfaces | no | yes |
| Add enum constants, change record components | no | yes |
| Reflection sees added methods and fields | through framework plugins | yes |

When a change can't be applied, HotBrew says so, keeps the previous version running and
suggests JetBrains Runtime for full support. Every other class in the batch still reloads.

### Spring

Built in, no configuration. Tested with Spring Boot 4.2; the plugin talks to Spring only through
reflection and long-standing APIs, so it isn't tied to one version.

- changed beans get their dependencies re-injected, with Spring's reflection caches cleared;
- new `@Component` / `@Service` / `@RestController` classes in scanned packages become beans;
- request mappings of changed controllers are re-registered (changed paths, removed handlers);
- on a stock JVM, endpoints added to an existing controller are registered and served, and new
  `@Autowired`, `@Inject`, `@Resource` and `@Value` fields in existing beans are injected;
- `@OnReload` instance methods of singleton beans are called.

### Jackson

Every `ObjectMapper` (Jackson 3, tested with 3.1, and Jackson 2) gets its serializer, deserializer and type caches cleared after a reload, so
changed annotations (`@JsonProperty`, `@JsonIgnore`, `@JsonFormat`, ...) and changed getters take
effect on the next request. On JetBrains Runtime added fields and getters show up in the JSON as
well; on a stock JVM they work in code but aren't serialized (HotBrew says so when it happens).

### Hibernate / JPA

When an `@Entity`, `@Embeddable`, `@MappedSuperclass` or `@Converter` class changes, or a new one
appears, the entity manager factory is rebuilt and HotBrew logs how long that took. Injected
`EntityManager`s, `EntityManagerFactory`s and Spring Data repositories keep working. With
`spring.jpa.hibernate.ddl-auto=update` the schema follows and data stays; `create-drop` starts
from an empty schema on each rebuild.

This covers factories managed by Spring (which is what Spring Boot sets up). Changed mappings
on existing fields, table and column names, queries and new entities work on any JVM; adding
persistent fields needs JetBrains Runtime, because Hibernate finds fields through reflection.

### Tomcat

See [HotBrew on Tomcat](#hotbrew-on-tomcat) at the top of this page.

## Performance

Measured with `java bench/Bench.java target/hotbrew-agent-*.jar` on a 4-core Linux VM, OpenJDK
21, an application of 2,000 classes:

| | |
| --- | --- |
| Reload, method body change, 1 class | 6 ms in the agent, 12 ms from file write to new code answering |
| Reload, added method and field, 1 class | 5.5 ms in the agent, 13 ms end to end |
| Reload, 100 changed classes in one compile | 22 ms in the agent, 32 ms end to end |
| Call to a method added by a reload | 0.30 ns, same as an original method (0.31 ns) |
| Added method reading an added field | 0.92 ns |
| Start-up cost | about 60 ms over plain `java` for 2,000 application classes, of which about 20 ms is the JVM's cost of loading any agent |

Why it's fast:

- **Nothing is instrumented up front.** Libraries are never touched. Application classes only get
  three tiny `Object` method stubs, spliced into the class file bytes without a bytecode library.
  The bytecode engine isn't even loaded until the first change that alters a class's shape.
- **Plain redefinition first.** Most edits only change method bodies; those go straight to the
  JVM. Only when it refuses does HotBrew rewrite the class.
- **invokedynamic, not reflection.** Code that reaches members added by a reload is linked through
  `invokedynamic` call sites guarded by a `SwitchPoint`. Once linked they are direct method handles
  that the JIT inlines, so added methods run at full speed. Polymorphic sites use an inline cache.
- **Batched and atomic.** One compile is one `redefineClasses` call, so the JVM deoptimises once.
- **Unchanged files are skipped** by content hash, so build tools that rewrite every class file
  cost nothing.

## How it works on a stock JVM

The JVM only lets an agent replace method bodies. For everything else HotBrew splits each new
class version in two:

1. **The host**: the class as the JVM first loaded it (same fields, same methods, same nest and
   record attributes) with the new bodies. Removed methods become stubs that call the superclass
   version (or throw `NoSuchMethodError`).
2. **A companion class** next to it, holding the added methods as static methods that take the
   object as their first parameter, plus extracted initializers for added fields.

Member accesses that might target something added are compiled to `invokedynamic` and resolved
at link time against the current version of every class involved, with virtual dispatch over
companions. Added fields live in a weak identity map per field. When a reload adds an override of
a superclass method, the superclass method gets a short prologue so code that wasn't recompiled
(and the JDK, for `toString` and friends) still reaches it. Classes loaded after a reload are
rewritten as they load so they can see added members too. Methods that a later version removes
stay reachable for code of the old version that is still on the stack.

On JetBrains Runtime with `-XX:+AllowEnhancedClassRedefinition` none of this is needed: HotBrew
detects the flag on the first reload and hands new class files to the JVM as they are.

## Configuration

Agent arguments (`-javaagent:hotbrew.jar=key=value,key=value`) or system properties
(`-Dhotbrew.key=value`):

| Key | Default | |
| --- | --- | --- |
| `dirs` | class path directories | Directories to watch, separated by the path separator or `;` |
| `quietMillis` | `20` | How long writes must pause before a batch is applied |
| `mode` | `auto` | `auto`, `stock` or `enhanced` |
| `objectStubs` | `true` | Add the `Object` method stubs that make adding `toString`/`equals`/`hashCode` reloadable |
| `bootRuntime` | `false` | Put the runtime on the boot class path, for class loaders that don't delegate to the application loader (OSGi). Turns off CDS for non-boot classes. |
| `verbose` | `false` | Log class names and decisions |
| `watch` | `true` | Watch directories (turn off to drive reloads yourself) |
| `reset` | none | Classes whose static maps and collections are emptied after every reload, separated by `;` |
| `resetStatics` | `false` | Empty the static maps and collections of each reloaded class |
| `resetLazy` | `false` | After every reload, set all lazily filled static maps and collections of the application to `null` (see [Resetting lazily filled collections](#resetting-lazily-filled-collections)) |
| `resetTo` | `empty` | What `reset` and `resetStatics` leave behind: `empty` collections, or `null` fields (`final` fields are always emptied) |

The agent can also be attached to a running JVM (`Agent-Class`), for example with
`jcmd <pid> JVMTI.agent_load /path/to/hotbrew-agent.jar`.

## Writing a plugin

Implement `dev.hotbrew.agent.ReloadListener` and list it in
`META-INF/services/dev.hotbrew.agent.ReloadListener`. It is called after each batch with the
reloaded classes and the names of new class files. `dev.hotbrew.agent.Shapes` exposes fields and
methods that reloads added, so a plugin can show them to a framework the way the Spring plugin does.

## Limitations

- On a stock JVM, constructors can't be added and the class hierarchy can't change (use
  JetBrains Runtime for those).
- Static initializers don't run again, except to initialise static fields a reload added.
- Added fields on objects that already exist get their declared initial value only when the
  initializer is a straight-line expression; otherwise they start at the default value.
- On a stock JVM, reflection (`getDeclaredMethods`, `getDeclaredFields`) shows classes as first
  loaded. The Spring plugin covers request mappings and injection; for new JSON properties, new
  persistent fields and other libraries that discover members reflectively, use JetBrains Runtime.
- Hibernate support needs a Spring-managed entity manager factory. Servlet filters and listeners
  added after start aren't registered (servlets are).
- Classes that implement `Serializable` directly don't get the `Object` method stubs (they would
  change the default `serialVersionUID`), so adding `toString` to them is seen only by recompiled
  callers.

## Building and testing

```
mvn verify                      # unit build plus end-to-end tests that edit running JVMs
java bench/Bench.java target/hotbrew-agent-0.1.0-SNAPSHOT.jar
```

The integration tests start real applications (plain Java, Spring Boot 4.2 with Jackson 3 and
Hibernate, and a servlet application on Tomcat 11) with the agent, recompile their sources and
check the running code. CI runs them on JDK 17, 21 and 25, and on
JetBrains Runtime with enhanced redefinition.

## License

MIT
