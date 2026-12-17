# HotBrew

Open source hot reloading for the JVM. Edit code, compile, and the running application picks up
the change in a few milliseconds, without a restart, including changes the JVM normally refuses:
new methods, new fields, new lambdas, new endpoints, new injected dependencies.

HotBrew is a single Java agent (about 300 KB, no dependencies beyond a shaded ASM). It works on
any JDK 17+ and switches to native redefinition when it runs on JetBrains Runtime.

```
[HotBrew] Watching [/work/shop/target/classes]
[HotBrew] Reloaded 1 class in 5.4 ms
[HotBrew] Spring: refreshed [orderController], added [discountService], 2 request mapping(s) re-registered
```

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

**Tomcat (standalone)**: in `bin/setenv.sh` (or `setenv.bat`):

```
export CATALINA_OPTS="$CATALINA_OPTS -javaagent:/home/you/tools/hotbrew-agent.jar"
```

Deploy the application as an exploded directory (an "exploded WAR" artifact in the IDE, or
`mvn war:exploded` with a context `docBase` pointing at it). HotBrew finds each web application's
`WEB-INF/classes` by itself. Leave the context's `reloadable` off: HotBrew replaces the restart.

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

Standalone and embedded (tested with Tomcat 11 and its real web application class loader, started
programmatically). Each web application's `WEB-INF/classes` is found through its class
loader and watched; the context is never restarted. New `@WebServlet` classes are registered and
changed URL patterns re-mapped. If your build writes classes somewhere else and copies them into
the exploded application, add that directory too: `-javaagent:hotbrew-agent.jar=dirs=target/classes`.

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
