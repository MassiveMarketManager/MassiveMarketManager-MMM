package com.massivemarketmanager.backend.auth;

import jakarta.validation.constraints.NotNull;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/** @param inactiveSeconds time since the last activity of the user; {@link TokenService#refresh} checks the range */
public record SessionRefreshRequest(@NotNull @JsonDeserialize(using = WholeNumber.class) Long inactiveSeconds) {

  /** Jackson alone would cut off a fraction and accept a number in quotes. */
  static class WholeNumber extends ValueDeserializer<Long> {
    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) {
      return parser.hasToken(JsonToken.VALUE_NUMBER_INT)
          ? (Long) parser.getLongValue()
          : (Long) context.handleUnexpectedToken(Long.class, parser);
    }
  }
}
