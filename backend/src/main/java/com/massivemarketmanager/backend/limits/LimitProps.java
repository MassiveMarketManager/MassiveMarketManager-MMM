package com.massivemarketmanager.backend.limits;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * All limits against password guessing, floods and overload (#102). Every value can be overridden,
 * e.g. {@code app.limits.sign-in.burst} together with {@code .refill} and {@code .per}.
 *
 * @param allRequests  generous: the backend also serves the pages, and an office shares one address
 * @param accountRequests requests with a valid access token, per account over all its tokens and addresses
 * @param refresh      refreshes and sign-outs per client, unless the next two have paid
 * @param sessionRefresh refreshes and sign-outs with a genuine cookie, per session
 * @param accountRefresh the same for all sessions of an account together; apart from accountRequests, so a
 *                     stolen access token cannot keep the owner from refreshing or signing out
 * @param failedSignIn wrong passwords per client over all addresses; the strongest protection of the
 *                     expensive password hashing
 * @param refund       successful sign-ins that give their attempt back, per account; without this
 *                     limit an attacker's own account would make attempts free
 * @param deviceSignIn sign-ins with a genuine device cookie, per cookie
 * @param accountSignIn the same for all device cookies of an account together: more than one cookie can take, so
 *                     whoever has copied one cannot keep the owner's other devices from signing in
 * @param allSignUps   sign-ups of everyone together; protects the mail quota (100 mails a day: at most
 *                     burst + refill sign-ups in 24 hours, each with up to two mails)
 * @param freeAttempts wrong passwords per client and address before the first pause; an IPv6 network (/48)
 *                     has four times as many for all its clients together
 * @param pauses       then these pauses, one after each further attempt; the last one stays
 * @param forgetAfter  time without attempts after which the count starts again
 * @param deviceAttempts wrong passwords with one device cookie before it exempts from nothing any more
 */
@ConfigurationProperties(prefix = "app.limits")
public record LimitProps(Rate allRequests, Rate accountRequests, Rate signIn, Rate verify, Rate signUp, Rate refresh,
    Rate sessionRefresh, Rate accountRefresh, Rate failedSignIn, Rate refund, Rate deviceSignIn, Rate accountSignIn,
    Rate allSignUps, Integer freeAttempts, List<Duration> pauses, Duration forgetAfter, Integer deviceAttempts) {

  public LimitProps {
    allRequests = or(allRequests, new Rate(300, 1200, Duration.ofMinutes(1)));
    accountRequests = or(accountRequests, new Rate(300, 1200, Duration.ofMinutes(1)));
    signIn = or(signIn, new Rate(20, 5, Duration.ofMinutes(1)));
    verify = or(verify, new Rate(10, 5, Duration.ofMinutes(1)));
    signUp = or(signUp, new Rate(5, 5, Duration.ofDays(1)));
    refresh = or(refresh, new Rate(60, 60, Duration.ofMinutes(1)));
    sessionRefresh = or(sessionRefresh, new Rate(20, 20, Duration.ofMinutes(1)));
    accountRefresh = or(accountRefresh, new Rate(120, 120, Duration.ofMinutes(1)));
    failedSignIn = or(failedSignIn, new Rate(20, 10, Duration.ofHours(1)));
    refund = or(refund, new Rate(5, 5, Duration.ofHours(1)));
    deviceSignIn = or(deviceSignIn, new Rate(10, 5, Duration.ofMinutes(1)));
    accountSignIn = or(accountSignIn, new Rate(40, 20, Duration.ofMinutes(1)));
    allSignUps = or(allSignUps, new Rate(20, 20, Duration.ofDays(1)));
    freeAttempts = or(freeAttempts, 5);
    pauses = pauses == null || pauses.isEmpty()
        ? List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofHours(1),
            Duration.ofHours(4), Duration.ofHours(24))
        : List.copyOf(pauses);
    forgetAfter = or(forgetAfter, Duration.ofHours(48));
    deviceAttempts = or(deviceAttempts, 20);
    if (freeAttempts < 1 || forgetAfter.compareTo(pauses.getLast()) <= 0) {
      throw new IllegalArgumentException("app.limits: at least one free attempt, and forget-after longer than the last pause");
    }
    if (deviceAttempts < 1) {
      throw new IllegalArgumentException("app.limits: at least one attempt with a device cookie");
    }
  }

  public static LimitProps defaults() {
    return new LimitProps(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
  }

  private static <T> T or(T value, T fallback) {
    return value == null ? fallback : value;
  }
}
