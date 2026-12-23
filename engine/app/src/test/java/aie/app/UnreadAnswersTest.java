package aie.app;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.trust.api.DataClass;
import aie.http.StreamLimit;
import aie.modules.conversation.api.Answers;
import aie.modules.conversation.api.Messages;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Point 96: clients that ask for a stream and do not read it keep no thread that others need. While 300 of them, more than
 * the 256 threads the JDK would make for them on an older Java, leave their answers unread, the next request is answered
 * at once. On a Java before 24 it is not so, and only the main class makes up for it (CarrierThreadsTest), so there this
 * says nothing. PackagedJarIT holds the same for clients that stop sending.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UnreadAnswersTest {

    /** Two tenants' servers, since one tenant has at most a quarter of the slots. */
    private static final Map<String, Owner> SERVER_KEYS = Map.of(TestApi.KEY, TestApi.OWNER,
            "aie_test_dev_" + "a".repeat(40), new Owner("key_a", "ten_a", "app_a"));

    @Test
    void clientsThatDoNotReadHoldUpNoOneElse() throws Exception {
        assumeFalse(CarrierThreads.areKept(CarrierThreads.JAVA), "This Java keeps a thread for each client that does not read");
        TestApi.StandInAnswers answers = new TestApi.StandInAnswers();
        answers.outcome = TestApi.StandInAnswers.Outcome.NEVER_ENDS;
        ConfigurableApplicationContext context = TestApi.start(key -> Optional.ofNullable(SERVER_KEYS.get(key)),
                new TestApi.StandInKeys(), new TestApi.StandInEndUsers(), new TestApi.StandInConversations(), answers,
                TestApi.NO_REPLAYS, new StreamLimit(StreamLimit.MOST), "--server.port=0");
        List<Socket> unread = new ArrayList<>();
        try {
            int port = TestApi.port(context);
            for (Map.Entry<String, Owner> server : SERVER_KEYS.entrySet()) {
                String answer = longAnswer(answers, server.getValue());
                for (int i = 0; i < 150; i++) {
                    unread.add(follow(port, server.getKey(), answer));
                }
            }
            for (Socket socket : unread) {
                socket.setSoTimeout(10_000);
                assertThat(new String(socket.getInputStream().readNBytes(12), ISO_8859_1)).as("each has its stream").isEqualTo("HTTP/1.1 200");
            }
            Thread.sleep(1_000);

            long asked = System.nanoTime();
            HttpResponse<String> answered = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                    + "/v1/conversations/conv_1")).timeout(Duration.ofSeconds(50)).build(), HttpResponse.BodyHandlers.ofString());

            assertThat(answered.statusCode()).isEqualTo(401);
            assertThat(Duration.ofNanos(System.nanoTime() - asked)).as("the time a request waits while no one reads 300 streams")
                    .isLessThan(Duration.ofSeconds(4));
        } finally {
            for (Socket socket : unread) {
                socket.close();
            }
            context.close();
        }
    }

    /** An answer whose events fill every buffer between the engine and a client that does not read: 12 MB of them. */
    private static String longAnswer(TestApi.StandInAnswers answers, Owner owner) {
        String answer = ((Answers.Start.Started) answers.ask(owner, "conv_1", "Hi", DataClass.PUBLIC)).asked().answer().messageId();
        List<Messages.Event> log = new ArrayList<>(answers.events.get(answer));
        String piece = "x".repeat(8_000);
        for (int i = 0; i < 1_500; i++) {
            log.add(new Messages.Event(answer, log.size() + 1, Messages.EventType.MESSAGE_DELTA, piece, null, null,
                    TestApi.StandInAnswers.ASKED_AT));
        }
        answers.events.put(answer, log);
        return answer;
    }

    /** A client with little room for what it is sent, which asks for the answer's events and leaves them there. */
    private static Socket follow(int port, String key, String answer) throws IOException {
        Socket socket = new Socket();
        socket.setReceiveBufferSize(2_048);
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
        socket.getOutputStream().write(("GET /v1/conversations/conv_1/messages/" + answer + "/events HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                + "Authorization: Bearer " + key + "\r\nAccept: text/event-stream\r\n\r\n").getBytes(ISO_8859_1));
        return socket;
    }
}
