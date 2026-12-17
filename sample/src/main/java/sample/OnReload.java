package sample;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * HotBrew calls methods carrying an annotation named {@code OnReload} after every reload. It goes
 * by the name, so the application declares the annotation itself and needs no HotBrew dependency.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface OnReload {
}
