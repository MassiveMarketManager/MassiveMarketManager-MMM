package com.massivemarketmanager.backend.auth;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A controller method that works only while public sign-up is open ({@link SignUpConfig}). Tied to the
 * method, not to a path, for the same reason as {@code Limited}.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@interface RequiresPublicSignUp {
}
