package aie.http;

import org.apache.coyote.AbstractProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Tomcat takes no more connections at a time than a third of the heap has room for (point 101). A connection costs memory
 * for as long as it is open, whatever its client does with it: after its first request it keeps the buffers of that, some
 * 90 KiB, until it closes, and with an answer that its client does not read, some 100 KiB. So 8,192 of them, as many as
 * Tomcat takes unless told otherwise, hold 700 MB and more, and one client that opened as many would end an instance with a
 * heap of 1 GB for good, though each request held no more than it may ({@link BodyLimitFilter},
 * {@link SentMessagesFilter}). Past the limit a connection waits until another closes, so the instance is slow to answer
 * new clients then, and goes on as before once they have gone. Only a proxy in front keeps one client from taking them all.
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
class TomcatConnections implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    /** What a connection holds at most besides what its request takes room for, with some to spare: 128 KiB. */
    static final long CONNECTION = 128 * 1024;
    /** The part of the heap that the connections may fill. */
    private static final int PART = 3;

    private static final Logger LOG = LoggerFactory.getLogger(TomcatConnections.class);

    /** After Spring Boot's own, which sets the limit of application.yaml: that stays the limit where the heap has room. */
    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addConnectorCustomizers(connector -> {
            AbstractProtocol<?> protocol = (AbstractProtocol<?>) connector.getProtocolHandler();
            long heap = Runtime.getRuntime().maxMemory();
            int most = most(heap, protocol.getMaxConnections());
            if (most != protocol.getMaxConnections()) {
                LOG.info("This instance takes {} connections at a time, not {}, as its heap of {} MiB has no room for more",
                        most, protocol.getMaxConnections(), heap / (1024 * 1024));
                protocol.setMaxConnections(most);
            }
        });
    }

    /**
     * How many connections there may be with a heap of so many bytes.
     *
     * @param configured the limit that was set, or -1 for none
     */
    static int most(long heap, int configured) {
        long fit = Math.max(1, heap / PART / CONNECTION);
        return configured < 0 || configured > fit ? Math.toIntExact(Math.min(fit, Integer.MAX_VALUE)) : configured;
    }
}
