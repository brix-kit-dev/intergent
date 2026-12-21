package aie.http;

import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * A client that asks before it sends a body (Expect: 100-continue) is told to go on when the engine first reads the body,
 * not as soon as the request comes, as Tomcat would. So a request refused before its body is read, as one over the body's
 * limit or without a credential is, gets its refusal before the client sends any of the body (point 85).
 */
@Component
class TomcatContinue implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addConnectorCustomizers(connector ->
                ((AbstractHttp11Protocol<?>) connector.getProtocolHandler()).setContinueResponseTiming("onRead"));
    }
}
