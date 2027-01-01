package aie.modules.conversation.internal;

import aie.core.Ids;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.SessionTokens;
import aie.core.trust.api.DataClass;
import aie.modules.conversation.api.Conversations;
import aie.modules.knowledge.api.Documents;
import aie.ports.DatabasePort;
import aie.ports.Row;
import java.util.Optional;

/**
 * {@link Conversations} on the database. Row-level security keeps each tenant to its own rows, and every lookup also
 * names the caller's application.
 */
public final class DatabaseConversations implements Conversations {

    private static final String ADD = """
            INSERT INTO conversation_conversations (conversation_id, tenant_id, application_id, end_user_id, assistant, locale)
            VALUES (?, ?, ?, ?, ?, ?)
            RETURNING conversation_id, end_user_id, assistant, locale, created_at, data_class_watermark
            """;
    private static final String FIND = """
            SELECT conversation_id, end_user_id, assistant, locale, created_at, data_class_watermark
            FROM conversation_conversations
            WHERE application_id = ? AND conversation_id = ?
            """;

    private final DatabasePort database;

    public DatabaseConversations(DatabasePort database) {
        this.database = database;
    }

    /** The locale has the same rule as the session token's, so a token's locale can start a conversation as it is. */
    @Override
    public Conversation start(Owner caller, String endUserId, String assistant, String locale) {
        if (!SessionTokens.isId(SessionTokens.END_USER_ID, endUserId)) {
            throw new IllegalArgumentException(
                    "A conversation's end user ID must match " + SessionTokens.END_USER_ID + ", and " + endUserId + " does not");
        }
        if (!Documents.EXTERNAL_ID.matcher(assistant).matches()) {
            throw new IllegalArgumentException(
                    "A conversation names an assistant by an ID of the host's, and " + assistant + " is none");
        }
        if (locale != null && !SessionTokens.standardLocale(locale).equals(Optional.of(locale))) {
            throw new IllegalArgumentException("A conversation's locale must be a language tag in standard form, and "
                    + locale + " is not");
        }
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(ADD, DatabaseConversations::conversation,
                Ids.next("conv"), caller.tenantId(), caller.applicationId(), endUserId, assistant, locale).getFirst());
    }

    @Override
    public Optional<Conversation> find(Owner caller, String conversationId) {
        return database.inTenantTx(caller.tenantId(), tx -> tx.query(
                FIND, DatabaseConversations::conversation, caller.applicationId(), conversationId)).stream().findFirst();
    }

    private static Conversation conversation(Row row) {
        return new Conversation(row.string("conversation_id"), row.string("end_user_id"), row.string("assistant"),
                row.string("locale"), row.time("created_at"), DataClass.fromWireName(row.string("data_class_watermark")).orElseThrow());
    }
}
