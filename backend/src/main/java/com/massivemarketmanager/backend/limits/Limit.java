package com.massivemarketmanager.backend.limits;

import java.util.function.Function;

/** What is limited per client. */
public enum Limit {
  /** Any request, whatever the path. */
  ALL_REQUESTS(LimitProps::allRequests),
  SIGN_IN(LimitProps::signIn),
  /** Confirming an address and checking a link. */
  VERIFY(LimitProps::verify),
  SIGN_UP(LimitProps::signUp),
  /** Refreshing and signing out. */
  REFRESH(LimitProps::refresh),
  /** Wrong passwords, over all addresses. */
  FAILED_SIGN_IN(LimitProps::failedSignIn);

  private final Function<LimitProps, Rate> rate;

  Limit(Function<LimitProps, Rate> rate) {
    this.rate = rate;
  }

  Rate rate(LimitProps props) {
    return rate.apply(props);
  }
}
