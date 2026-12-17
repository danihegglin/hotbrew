# HotBrew

Open source hot reloading for the JVM. Edit code, compile, and the running application picks up
the change in a few milliseconds, without a restart, including changes the JVM normally refuses:
new methods, new fields, new lambdas, new endpoints, new injected dependencies.

HotBrew is a single Java agent (about 250 KB, no dependencies beyond a shaded ASM). It works on
any JDK 17+ and switches to native redefinition when it runs on JetBrains Runtime.

```
[HotBrew] Watching [/work/shop/target/classes]
[HotBrew] Reloaded 1 class in 5.4 ms
[HotBrew] Spring: refreshed [orderController], added [discountService], 2 request mapping(s) re-registered
```

## Quick start

1. Build the agent (or grab it from a release):

   ```
   mvn package
   # -> target/hotbrew-agent-0.1.0-SNAPSHOT.jar
   ```

2. Start your application with it:

   ```
   java -javaagent:hotbrew-agent.jar -cp target/classes:... com.example.App
   ```

   HotBrew watches every directory on the class path. To watch others, pass them:
   `-javaagent:hotbrew-agent.jar=dirs=build/classes/java/main`.

3. Compile while it runs. Any compiler works because HotBrew watches class files, not sources:
   - IntelliJ IDEA: Build > Build Project (Ctrl+F9), or turn on "Build project automatically"
     and "Allow auto-make to start even if developed application is currently running".
   - Eclipse / VS Code: automatic build is on by default.
   - Maven: `mvn compile`. Gradle: `./gradlew -t classes` keeps compiling on save.

Each compile becomes one reload batch: HotBrew waits until writes go quiet, then applies every
changed class in a single atomic redefinition.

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
  `@Autowired`, `@Inject`, `@Resource` and `@Value` fields in existing beans are injected.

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
  loaded. The Spring plugin covers request mappings and injection; other frameworks that discover
  members reflectively need a plugin or JetBrains Runtime.
- Classes that implement `Serializable` directly don't get the `Object` method stubs (they would
  change the default `serialVersionUID`), so adding `toString` to them is seen only by recompiled
  callers.

## Building and testing

```
mvn verify                      # unit build plus end-to-end tests that edit running JVMs
java bench/Bench.java target/hotbrew-agent-0.1.0-SNAPSHOT.jar
```

The integration tests start real applications (including a Spring Boot 4.2 app) with the agent,
recompile their sources and check the running code. CI runs them on JDK 17, 21 and 25, and on
JetBrains Runtime with enhanced redefinition.

## License

MIT
