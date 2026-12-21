package aie.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import java.io.InputStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** What a real server cannot show: a body's count once a reader went on after the body passed the limit. */
class BodyLimitFilterTest {

    /** A body sent without its length, 100 bytes past the limit. */
    private final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/conversations/conv_1/messages") {

        @Override
        public long getContentLengthLong() {
            return -1;
        }
    };
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    /** Every read after the first byte past the limit fails as that one did, and reads nothing more of the body. */
    @Test
    void aBodyPastTheLimitStaysPastIt() throws Exception {
        request.setAttribute(ApiKeyFilter.CALLER, new Owner("key_1", "ten_1", "app_1"));
        request.setContent(new byte[BodyLimitFilter.MAX_BODY + 100]);
        InputStream sent = request.getInputStream();

        new BodyLimitFilter(BodyLimits.DEFAULT).doFilter(request, response, (limited, unused) -> {
            InputStream body = limited.getInputStream();
            assertThatThrownBy(() -> body.readNBytes(BodyLimitFilter.MAX_BODY + 1)).isInstanceOf(BodyLimitFilter.TooLarge.class);
            int left = sent.available();

            assertThatThrownBy(() -> body.read(new byte[10], 0, 10)).isInstanceOf(BodyLimitFilter.TooLarge.class);
            assertThatThrownBy(body::read).isInstanceOf(BodyLimitFilter.TooLarge.class);
            assertThat(sent.available()).as("what is left of the body").isEqualTo(left);
            throw new BodyLimitFilter.TooLarge(BodyLimitFilter.MAX_BODY);
        });

        assertThat(response.getStatus()).isEqualTo(413);
    }

    /** Before any credential is known, a body is at most 64 KiB, on any path and whoever reads it (point 92). */
    @Test
    void aBodyReadBeforeAnyCredentialIsAtMost64KiB() throws Exception {
        MockHttpServletRequest anywhere = new MockHttpServletRequest("PUT", "/anything") {

            @Override
            public long getContentLengthLong() {
                return -1;
            }
        };
        anywhere.setContent(new byte[64 * 1024 + 100]);

        new BodyLimitFilter(BodyLimits.DEFAULT).doFilter(anywhere, response, (limited, unused) ->
                assertThatThrownBy(() -> limited.getInputStream().readNBytes(BodyLimitFilter.MAX_BODY))
                        .isInstanceOf(BodyLimitFilter.TooLarge.class).hasMessage("The body may be at most 64 KiB"));
    }
}
