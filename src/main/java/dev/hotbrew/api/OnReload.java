package dev.hotbrew.api;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a method HotBrew calls after every reload, typically to clear caches that hold results
 * computed by the old code.
 *
 * <ul>
 *   <li>Static methods are called on any application class.</li>
 *   <li>Instance methods are called on Spring singleton beans.</li>
 * </ul>
 *
 * The method takes no parameters, or one {@code Set<Class<?>>} with the classes just reloaded.
 *
 * <p>You don't need this class on your class path: HotBrew recognises any annotation named
 * {@code OnReload}, so you can declare your own in your code base and keep production builds free
 * of HotBrew.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface OnReload {
}
