package com.massivemarketmanager.backend.limits;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Limits a controller method per client. Tied to the method, not to a path: paths can be written in
 * several ways ("/api/auth/sign%2Din") and a filter comparing them would be bypassed.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Limited {
  Limit value();
}
