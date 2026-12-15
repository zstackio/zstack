package org.zstack.header.rest;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Allows HTTP for the specified methods on a static String path field.
 * The full path must match. Each {@code .*} or {@code {name}} matches one nonempty segment.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.FIELD)
public @interface AllowLegacy {
    /** HTTP methods allowed for this path. Defaults to POST. */
    String[] methods() default {"POST"};
}
