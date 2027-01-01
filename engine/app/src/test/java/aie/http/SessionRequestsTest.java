package aie.http;

import static org.assertj.core.api.Assertions.assertThat;

import aie.core.tenancy.api.SessionGroups;
import aie.http.api.model.CreateAnonymousSessionRequest;
import aie.http.api.model.CreateConversationRequest;
import aie.http.api.model.CreateMessageRequest;
import aie.http.api.model.CreateSessionRequest;
import aie.http.api.model.RetrieveRequest;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.lang.reflect.AnnotatedParameterizedType;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The limits that {@link SessionRequests} checks are the contract's. The model generated from the contract carries
 * them as annotations, which nothing enforces at run time, so this test holds the two together. Context keys have no
 * annotation, because the generator ignores {@code propertyNames}; guard's SessionLimitsTest pins those in the contract.
 */
class SessionRequestsTest {

    @Test
    void theHostsIdHasTheContractsLength() throws Exception {
        Size size = getter("getExternalUserId").getAnnotation(Size.class);

        assertThat(size.min()).isEqualTo(1);
        assertThat(size.max()).isEqualTo(SessionRequests.MAX_EXTERNAL_ID);
    }

    @Test
    void scopesHaveTheContractsLimits() throws Exception {
        AnnotatedType scope = typeArgument("getScopes", 0);

        assertThat(getter("getScopes").getAnnotation(Size.class).max()).isEqualTo(SessionRequests.MAX_SCOPES);
        assertThat(scope.getAnnotation(Size.class).min()).isEqualTo(1);
        assertThat(scope.getAnnotation(Size.class).max()).isEqualTo(SessionRequests.MAX_SCOPE);
        assertThat(scope.getAnnotation(Pattern.class).regexp()).isEqualTo("^" + SessionRequests.NAME.pattern() + "$");
    }

    @Test
    void contextHasTheContractsLimits() throws Exception {
        assertThat(getter("getContext").getAnnotation(Size.class).max()).isEqualTo(SessionRequests.MAX_CONTEXT);
        assertThat(typeArgument("getContext", 1).getAnnotation(Size.class).max()).isEqualTo(SessionRequests.MAX_CONTEXT_VALUE);
    }

    /** The groups of a session, and those that a server names with a conversation, a question or a search (points 160 and 164). */
    @Test
    void groupsHaveTheContractsLimits() throws Exception {
        for (Class<?> body : List.of(CreateSessionRequest.class, CreateConversationRequest.class, CreateMessageRequest.class,
                RetrieveRequest.class)) {
            Method groups = body.getMethod("getGroups");
            Size group = typeArgument(groups, 0).getAnnotation(Size.class);

            assertThat(groups.getAnnotation(Size.class).max()).as(body.getSimpleName()).isEqualTo(SessionGroups.MAX_GROUPS);
            assertThat(group.min()).isEqualTo(1);
            assertThat(group.max()).isEqualTo(SessionRequests.MAX_EXTERNAL_ID);
        }
    }

    /** An anonymous session's previous_token (point 43). */
    @Test
    void aPreviousTokenHasTheContractsLength() throws Exception {
        Size size = CreateAnonymousSessionRequest.class.getMethod("getPreviousToken").getAnnotation(Size.class);

        assertThat(size.min()).isZero();
        assertThat(size.max()).isEqualTo(SessionRequests.MAX_PREVIOUS_TOKEN);
    }

    private static Method getter(String name) throws NoSuchMethodException {
        return CreateSessionRequest.class.getMethod(name);
    }

    /** An element type of a getter's List or Map, with its type-use annotations. */
    private static AnnotatedType typeArgument(String getter, int index) throws NoSuchMethodException {
        return typeArgument(getter(getter), index);
    }

    private static AnnotatedType typeArgument(Method getter, int index) {
        return ((AnnotatedParameterizedType) getter.getAnnotatedReturnType()).getAnnotatedActualTypeArguments()[index];
    }
}
