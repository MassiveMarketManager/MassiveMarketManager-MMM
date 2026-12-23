package com.massivemarketmanager.backend.auth;

import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Password text of an acceptable length ({@link Passwords}). A new password sets
 * {@code min = Passwords.MIN_NEW_LENGTH}; sign-in sets no minimum, so a short password is simply a
 * wrong one. Null is left to {@code @NotBlank}.
 */
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT})
@Retention(RetentionPolicy.RUNTIME)
@Constraint(validatedBy = ValidPassword.Validator.class)
public @interface ValidPassword {

  int min() default 1;

  String message() default "invalid password";

  Class<?>[] groups() default {};

  Class<? extends Payload>[] payload() default {};

  class Validator implements ConstraintValidator<ValidPassword, String> {

    private int min;

    @Override
    public void initialize(ValidPassword constraint) {
      min = constraint.min();
    }

    @Override
    public boolean isValid(String password, ConstraintValidatorContext context) {
      if (password == null) {
        return true;
      }
      if (Passwords.isTooLongToRead(password) || !Passwords.isWellFormed(password)) {
        return false;
      }
      int length = Passwords.length(password);
      return length >= min && length <= Passwords.MAX_LENGTH;
    }
  }
}
