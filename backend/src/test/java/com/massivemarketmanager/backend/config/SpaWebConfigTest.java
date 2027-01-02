package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.cache.Cache;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.servlet.resource.CachingResourceResolver;
import org.springframework.web.servlet.resource.CachingResourceTransformer;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

class SpaWebConfigTest {

  @TempDir Path classpath;

  /** The built frontend is not part of the test classpath, so every test brings its own small one. */
  @BeforeEach
  void frontend() throws IOException {
    write("index.html", "the page");
    write("robots.txt", "a real file");
    write("robots.txt.gz", "a real file, gz");
    write("assets/app.js", "the script");
    write("assets/app.js.br", "the script, br");
  }

  @ParameterizedTest
  @CsvSource({"/, robots.txt", "/assets/, app.js"})
  void lookupsAreNotKept(String folder, String file) {
    run((mvc, context) -> {
      askForUnknownPathsAndAFile(mvc, folder, file);

      assertThat(cachedLookups(context, folder + "**")).isEmpty();
    });
  }

  /** Without this, the test above would also be green if it looked in the wrong place. */
  @Test
  void keptLookupsWouldBeSeen() {
    run((mvc, context) -> {
      askForUnknownPathsAndAFile(mvc, "/kept/", "app.js");

      assertThat(cachedLookups(context, "/kept/**")).anySatisfy(key -> assertThat(key.toString()).contains("app.js"));
    });
  }

  @ParameterizedTest
  @ValueSource(strings = {"/", "/index.html", "/auth/verify"})
  void thePageIsServedAndAskedForAgainEachTime(String path) {
    run((mvc, context) -> {
      var response = answer(mvc, path, "identity");

      assertThat(response.getStatus()).isEqualTo(200);
      assertThat(response.getContentType()).startsWith("text/html");
      assertThat(response.getContentAsString()).isEqualTo("the page");
      assertThat(response.getHeader("Cache-Control")).isEqualTo("no-cache");
    });
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
      "/robots.txt    | identity |      | a real file     | no-cache",
      "/robots.txt    | gzip     | gzip | a real file, gz | no-cache",
      "/assets/app.js | identity |      | the script      | max-age=31536000, public",
      "/assets/app.js | br       | br   | the script, br  | max-age=31536000, public"})
  void filesAreServedPreCompressedWhenTheBrowserAcceptsIt(String path, String accepted, String encoding, String body,
      String cacheControl) {
    run((mvc, context) -> {
      var response = answer(mvc, path, accepted);

      assertThat(response.getStatus()).isEqualTo(200);
      assertThat(response.getContentAsString()).isEqualTo(body);
      assertThat(response.getHeader("Content-Encoding")).isEqualTo(encoding);
      assertThat(response.getHeader("Cache-Control")).isEqualTo(cacheControl);
    });
  }

  /**
   * After a rollback the browser has a newer page than the server. "Not modified" would make it keep that page, whose
   * scripts the server does not have, and with it the older answer headers.
   */
  @ParameterizedTest
  @ValueSource(strings = {"/index.html", "/auth/verify"})
  void aNewerPageInTheBrowserIsReplaced(String path) {
    run((mvc, context) -> {
      var response = mvc.perform(get(path)
          .header("If-Modified-Since", "Fri, 01 Jan 2100 00:00:00 GMT")).andReturn().getResponse();

      assertThat(response.getStatus()).isEqualTo(200);
      assertThat(response.getContentAsString()).isEqualTo("the page");
      assertThat(response.getHeader("Last-Modified")).isNull();
    });
  }

  /** Without security: a signed-in user gets as far as this with an unknown path of the API. */
  @ParameterizedTest
  @ValueSource(strings = {"/assets/missing.js", "/api/unknown"})
  void aMissingAssetOrEndpointIsNotAnsweredWithThePage(String path) {
    run((mvc, context) -> assertThat(answer(mvc, path, "identity").getStatus()).isEqualTo(404));
  }

  /** As in the image of the dev stack (#247). What the client and the log get: MissingPageWebTest. */
  @ParameterizedTest
  @CsvSource({"/, 404", "/index.html, 404", "/auth/verify, 404", "/robots.txt, 200"})
  void withoutThePageOnlyRealFilesAreServed(String path, int status) throws IOException {
    Files.delete(classpath.resolve("static/index.html"));

    run((mvc, context) -> assertThat(answer(mvc, path, "identity").getStatus()).isEqualTo(status));
  }

  private interface Check {
    void with(MockMvc mvc, WebApplicationContext context) throws Exception;
  }

  private void run(Check check) {
    new WebApplicationContextRunner()
        .withClassLoader(new FrontendFirst(classpath))
        .withConfiguration(AutoConfigurations.of(WebMvcAutoConfiguration.class))
        .withUserConfiguration(SpaWebConfig.class, KeepingLookups.class)
        .run(context -> check.with(MockMvcBuilders.webAppContextSetup(context).build(), context));
  }

  /** Only for comparison: the same assets under another path, with the lookups kept. */
  private static class KeepingLookups implements WebMvcConfigurer {

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
      registry.addResourceHandler("/kept/**").addResourceLocations("classpath:/static/assets/").resourceChain(true);
    }
  }

  /** Both kinds, because not every handler finds something for an unknown path. */
  private static void askForUnknownPathsAndAFile(MockMvc mvc, String folder, String file) throws Exception {
    for (int i = 0; i < 50; i++) {
      answer(mvc, folder + "unknown/" + i, "identity");
    }
    assertThat(answer(mvc, folder + file, "identity").getStatus()).isEqualTo(200);
  }

  /** MockMvc only notes a forward, so the welcome page needs the second step that the server does by itself. */
  private static MockHttpServletResponse answer(MockMvc mvc, String path, String acceptedEncoding) throws Exception {
    var response = mvc.perform(get(path).header("Accept-Encoding", acceptedEncoding)).andReturn().getResponse();
    String forwardedTo = response.getForwardedUrl();
    return forwardedTo == null ? response : answer(mvc, "/" + forwardedTo, acceptedEncoding);
  }

  private static List<Object> cachedLookups(WebApplicationContext context, String pattern) {
    var mapping = context.getBean("resourceHandlerMapping", SimpleUrlHandlerMapping.class);
    var handler = (ResourceHttpRequestHandler) mapping.getHandlerMap().get(pattern);
    List<Cache> caches = new ArrayList<>();
    handler.getResourceResolvers().forEach(resolver -> {
      if (resolver instanceof CachingResourceResolver caching) {
        caches.add(caching.getCache());
      }
    });
    handler.getResourceTransformers().forEach(transformer -> {
      if (transformer instanceof CachingResourceTransformer caching) {
        caches.add(caching.getCache());
      }
    });
    List<Object> lookups = new ArrayList<>();
    caches.forEach(cache -> lookups.addAll(((Map<?, ?>) cache.getNativeCache()).keySet()));
    return lookups;
  }

  private void write(String name, String content) throws IOException {
    Path file = classpath.resolve("static").resolve(name);
    Files.createDirectories(file.getParent());
    Files.writeString(file, content);
  }

  /** Looks for static files only here, so that a frontend built into target/classes does not change the result. */
  private static class FrontendFirst extends URLClassLoader {

    FrontendFirst(Path classpath) {
      super(new URL[] {url(classpath)}, SpaWebConfigTest.class.getClassLoader());
    }

    @Override
    public URL getResource(String name) {
      URL own = findResource(name);
      return own != null || name.startsWith("static/") ? own : super.getResource(name);
    }

    private static URL url(Path directory) {
      try {
        return directory.toUri().toURL();
      } catch (IOException e) {
        throw new IllegalStateException(e);
      }
    }
  }
}
