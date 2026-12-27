package com.massivemarketmanager.backend.exception;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.ConversionNotSupportedException;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.accept.ContentNegotiationStrategy;
import org.springframework.web.accept.HeaderContentNegotiationStrategy;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.support.DefaultHandlerExceptionResolver;

/**
 * Errors are answered as JSON whatever the request accepts, and errors of the client leave no log line.
 * Applies to every handler in {@link GlobalExceptionHandler}, to the errors Spring MVC answers itself and
 * to everything that is sent to /error. All other answers are negotiated as usual, up to MAX_ENTRIES.
 */
@Configuration
class JsonErrorConfig implements WebMvcConfigurer {

  /** Set as soon as handling a request has failed. */
  private static final String FAILED = JsonErrorConfig.class.getName() + ".failed";

  @Override
  public void configureContentNegotiation(ContentNegotiationConfigurer configurer) {
    // The second one is asked if the first one has no preference.
    configurer.strategies(List.of(JsonErrorConfig::jsonForErrors, new LimitedHeader()));
  }

  /** Spring's default, but a header with too many entries is answered like an unreadable one: 406. */
  private static final class LimitedHeader extends HeaderContentNegotiationStrategy {

    /**
     * Spring sorts at most 50 combinations of an entry with a type we can write objects as, and there are
     * three of those (JSON, +json and YAML). Browsers send up to about ten entries.
     */
    private static final int MAX_ENTRIES = 16;

    @Override
    public List<MediaType> resolveMediaTypes(@NonNull NativeWebRequest request) throws HttpMediaTypeNotAcceptableException {
      var accepted = super.resolveMediaTypes(request);
      if (accepted.size() > MAX_ENTRIES) {
        throw new HttpMediaTypeNotAcceptableException("Too many entries in the Accept header");
      }
      return accepted;
    }
  }

  private static List<MediaType> jsonForErrors(NativeWebRequest webRequest) {
    var request = webRequest.getNativeRequest(HttpServletRequest.class);
    boolean error = request != null
        && (request.getServletPath().equals("/error") || request.getAttribute(FAILED) != null);
    return error ? List.of(MediaType.APPLICATION_JSON) : ContentNegotiationStrategy.MEDIA_TYPE_ALL_LIST;
  }

  @Override
  public void extendHandlerExceptionResolvers(List<HandlerExceptionResolver> resolvers) {
    resolvers.replaceAll(resolver ->
        resolver instanceof DefaultHandlerExceptionResolver ? new ServerErrorsLoggedOnly() : resolver);
    // Asked first and never answers: it only marks the request for the resolvers after it.
    resolvers.addFirst((request, _, _, _) -> {
      request.setAttribute(FAILED, true);
      return null;
    });
  }

  /** Spring's answers to its own exceptions, but without its warning for each error of the client. */
  private static final class ServerErrorsLoggedOnly extends DefaultHandlerExceptionResolver {

    ServerErrorsLoggedOnly() {
      setWarnLogCategory(DefaultHandlerExceptionResolver.class.getName()); // not the name of this class
    }

    @Override
    protected void logException(@NonNull Exception ex, @NonNull HttpServletRequest request) {
      if (!isErrorOfTheClient(ex)) {
        super.logException(ex, request);
      }
    }

    private static boolean isErrorOfTheClient(Exception ex) {
      if (ex instanceof ErrorResponse answer) {
        return answer.getStatusCode().is4xxClientError();
      }
      // Not an ErrorResponse, although Spring answers it with 400, and its message can quote the request. The
      // subclass is a missing converter, a mistake of ours: Spring answers it with 500.
      return ex instanceof TypeMismatchException && !(ex instanceof ConversionNotSupportedException);
    }
  }
}
