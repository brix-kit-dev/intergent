package aie.http;

import org.apache.coyote.http11.AbstractHttp11Protocol;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * How Tomcat waits for a request's body. A client that asks before it sends a body (Expect: 100-continue) is told to go on
 * when the engine first reads the body, not as soon as the request comes, as Tomcat would: so a request refused before
 * its body is read, as one over the body's limit or without a credential is, gets its refusal before the client sends
 * any of the body (point 85). And Tomcat waits at most half of {@link BodyLimits#deadline()} for the next bytes of a
 * body, where it would wait a minute, so that a body that stops coming is refused in time ({@link BodyLimitFilter},
 * point 92). That wait holds as well for what Tomcat reads of a body to throw away once the answer is out, though no
 * deadline does: a client that sends a byte every few seconds keeps its connection then, as one that sends the head of
 * its request that way does. Only a proxy in front of the instance stops that (README).
 */
@Component
class TomcatBodies implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private final BodyLimits limits;

    TomcatBodies(ObjectProvider<BodyLimits> limits) {
        this.limits = limits.getIfAvailable(() -> BodyLimits.DEFAULT);
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addConnectorCustomizers(connector -> {
            AbstractHttp11Protocol<?> protocol = (AbstractHttp11Protocol<?>) connector.getProtocolHandler();
            protocol.setContinueResponseTiming("onRead");
            protocol.setDisableUploadTimeout(false);
            protocol.setConnectionUploadTimeout(Math.toIntExact(limits.deadline().dividedBy(2).toMillis()));
        });
    }
}
