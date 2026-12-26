package aie.core.gateway.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import aie.core.gateway.api.ModelSpec.Capability;
import aie.core.gateway.api.ModelSpec.Payer;
import aie.core.gateway.api.ModelSpec.Price;
import aie.core.trust.api.CheckMode;
import aie.core.trust.api.DataClass;
import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** M3-1: a model of the registry holds what its contract allows (blueprint 8.3), and the contract fits its classes (7.3). */
class ModelSpecTest {

    private static final Set<Capability> TEXT = Set.of(Capability.TEXT);
    private static final Price PRICE = new Price(new BigDecimal("3"), new BigDecimal("15"));

    private static ModelSpec model(int retentionDays, boolean training, DataClass maxDataClass) {
        return new ModelSpec("bedrock-jp/claude-sonnet-5-5", "anthropic", "claude", "jp", retentionDays, training, maxDataClass, TEXT, PRICE);
    }

    @Test
    void aModelKeepsWhatItsContractSays() {
        ModelSpec model = model(30, false, DataClass.PERSONAL);

        assertThat(model.retentionDays()).isEqualTo(30);
        assertThat(model.maxDataClass()).isEqualTo(DataClass.PERSONAL);
        assertThat(model.price()).isEqualTo(PRICE);
    }

    /** Public data may go to a model that trains on it; from internal up, it may not (blueprint 7.3). */
    @Test
    void fromInternalUpTheProviderMayNotTrainOnTheData() {
        assertThat(model(30, true, DataClass.PUBLIC).training()).isTrue();
        for (DataClass dataClass : EnumSet.range(DataClass.INTERNAL, DataClass.SENSITIVE)) {
            assertThatThrownBy(() -> model(0, true, dataClass))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("The model bedrock-jp/claude-sonnet-5-5 takes " + dataClass.wireName()
                            + " data, so its provider may not train on it (blueprint 7.3)");
        }
    }

    /** Only a contract that keeps nothing may take sensitive data; personal data may be kept for a while. */
    @Test
    void sensitiveDataNeedsAContractThatKeepsNothing() {
        assertThat(model(0, false, DataClass.SENSITIVE).retentionDays()).isZero();
        assertThat(model(30, false, DataClass.PERSONAL).retentionDays()).isEqualTo(30);
        assertThatThrownBy(() -> model(1, false, DataClass.SENSITIVE))
                .hasMessage("The model bedrock-jp/claude-sonnet-5-5 takes sensitive data, so its contract must keep nothing (blueprint 7.3)");
    }

    @Test
    void everyFieldIsChecked() {
        assertThatThrownBy(() -> new ModelSpec("Claude", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, TEXT, PRICE))
                .hasMessage("A model's id is a deployment and a model such as bedrock-jp/sonnet, in lower-case letters, digits and . _ -,"
                        + " not Claude");
        assertThatThrownBy(() -> new ModelSpec("a/b/c", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, TEXT, PRICE))
                .hasMessageStartingWith("A model's id is");
        assertThatThrownBy(() -> new ModelSpec("m", "Anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, TEXT, PRICE))
                .hasMessage("The model m needs its adapter in lower-case letters, digits and -, not Anthropic");
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", null, "jp", 0, false, DataClass.PUBLIC, TEXT, PRICE))
                .hasMessage("The model m needs its family in lower-case letters, digits and -, not null");
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", "claude", "", 0, false, DataClass.PUBLIC, TEXT, PRICE))
                .hasMessage("The model m needs its place of processing in lower-case letters, digits and -, not ");
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", "claude", "jp", -1, false, DataClass.PUBLIC, TEXT, PRICE))
                .hasMessage("The model m cannot keep data for less than no time");
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", "claude", "jp", 0, false, null, TEXT, PRICE))
                .hasMessage("The model m needs the highest data class it takes");
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, Set.of(), PRICE))
                .hasMessage("The model m needs its capabilities, text at least for an answer");
        Set<Capability> withNull = new HashSet<>(TEXT);
        withNull.add(null);
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, withNull, PRICE))
                .hasMessage("The model m needs its capabilities, text at least for an answer");
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, TEXT, null))
                .hasMessage("The model m needs its price");
    }

    /** A model's capabilities do not change after it is made, whatever happens to the set it was given. */
    @Test
    void theCapabilitiesAreCopied() {
        Set<Capability> given = new HashSet<>(Set.of(Capability.TEXT, Capability.TOOLS));
        ModelSpec model = new ModelSpec("m", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, given, PRICE);
        given.clear();

        assertThat(model.capabilities()).containsExactlyInAnyOrder(Capability.TEXT, Capability.TOOLS);
    }

    /** ADR-0002: whose key may call a model is the region pack's to say; without a word from it, only the platform's. */
    @Test
    void thePlatformPaysUnlessThePackSaysOtherwise() {
        assertThat(model(30, false, DataClass.INTERNAL).paidBy()).containsExactly(Payer.PLATFORM);
        Set<Payer> given = new HashSet<>(Set.of(Payer.PLATFORM, Payer.TENANT));
        ModelSpec either = new ModelSpec("m", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, TEXT, PRICE, given);
        given.clear();

        assertThat(either.paidBy()).containsExactlyInAnyOrder(Payer.PLATFORM, Payer.TENANT);
        assertThat(new ModelSpec("m", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, TEXT, PRICE, Set.of(Payer.TENANT))
                .paidBy()).containsExactly(Payer.TENANT);
    }

    @Test
    void someoneMustPayForAModel() {
        String message = "The model m needs whose key may call it: the platform's, a tenant's or both";
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, TEXT, PRICE, Set.of()))
                .hasMessage(message);
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, TEXT, PRICE, null))
                .hasMessage(message);
        Set<Payer> withNull = new HashSet<>(Set.of(Payer.PLATFORM));
        withNull.add(null);
        assertThatThrownBy(() -> new ModelSpec("m", "anthropic", "claude", "jp", 0, false, DataClass.PUBLIC, TEXT, PRICE, withNull))
                .hasMessage(message);
    }

    @Test
    void aPayerGoesByItsNameInThePack() {
        assertThat(Payer.PLATFORM.wireName()).isEqualTo("platform");
        assertThat(Payer.TENANT.wireName()).isEqualTo("tenant");
        assertThat(Payer.fromWireName("tenant")).contains(Payer.TENANT);
        assertThat(Payer.fromWireName("Tenant")).isEmpty();
        assertThat(Payer.fromWireName(null)).isEmpty();
    }

    @Test
    void aPriceIsZeroOrMore() {
        assertThat(new Price(BigDecimal.ZERO, BigDecimal.ZERO).input()).isZero();
        assertThatThrownBy(() -> new Price(new BigDecimal("-0.01"), BigDecimal.ONE))
                .hasMessage("A price is a cost per million tokens in and out, zero or more, not -0.01 and 1");
        assertThatThrownBy(() -> new Price(BigDecimal.ONE, new BigDecimal("-1"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Price(null, BigDecimal.ONE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Price(BigDecimal.ONE, null)).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * M3-6-1: what a call cost is the tokens in and out at the price of a million, exactly: no rounding, however small
     * or large, so that a month of calls sums to what they cost.
     */
    @Test
    void aCallCostsItsTokensAtTheirPriceExactly() {
        Price price = new Price(new BigDecimal("3"), new BigDecimal("15"));

        assertThat(price.cost(1234, 567, 0, 0)).isEqualByComparingTo("0.012207");
        assertThat(price.cost(1, 0, 0, 0)).isEqualByComparingTo("0.000003");
        assertThat(new Price(new BigDecimal("0.075"), new BigDecimal("0.3")).cost(1, 1, 0, 0)).isEqualByComparingTo("0.000000375");
        assertThat(price.cost(0, 0, 0, 0)).isEqualByComparingTo("0");
        assertThat(price.cost(Long.MAX_VALUE, Long.MAX_VALUE, 0, 0)).isEqualByComparingTo(
                new BigDecimal(Long.MAX_VALUE).multiply(new BigDecimal("18")).movePointLeft(6));
        assertThat(Price.FREE.cost(1_000_000, 1_000_000, 0, 0)).isEqualByComparingTo("0");
        assertThatThrownBy(() -> price.cost(-1, 0, 0, 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A call uses 0 tokens or more, not -1 and 0");
        assertThatThrownBy(() -> price.cost(0, -1, 0, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Point 121: a call whose input is longer than the price's limit costs the higher price for all of its tokens, not only
     * for those above the limit, as Anthropic and OpenAI charge it.
     */
    @Test
    void aLongInputCostsTheHigherPriceForTheWholeCall() {
        Price price = new Price(new BigDecimal("0.10"), new BigDecimal("0.50"), new BigDecimal("0.10"), new BigDecimal("0.10"),
                new Price.Above(100_000, new Price(new BigDecimal("0.50"), new BigDecimal("2.50"))));

        assertThat(price.cost(100_000, 1000, 0, 0)).as("the longest at the usual price").isEqualByComparingTo("0.0105");
        assertThat(price.cost(100_001, 1000, 0, 0)).as("one token more").isEqualByComparingTo("0.0525005");
        assertThat(price.cost(1000, 100_001, 0, 0)).as("a long answer to a short input").isEqualByComparingTo("0.0501005");
        assertThatThrownBy(() -> price.cost(-1, 0, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Price.Above(0, Price.FREE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Price.Above(1, null)).isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Point 137: the input that the provider read from its cache, or wrote to it, costs its own price in place of the
     * usual one, above the price's limit too, which the whole input counts for, as OpenAI charges it.
     */
    @Test
    void inputReadFromACacheOrWrittenToItCostsItsOwnPrice() {
        Price price = new Price(new BigDecimal("0.10"), new BigDecimal("0.50"), new BigDecimal("0.01"), new BigDecimal("0.125"),
                new Price.Above(272_000, new Price(new BigDecimal("0.20"), new BigDecimal("0.75"), new BigDecimal("0.02"),
                        new BigDecimal("0.25"), null)));

        assertThat(price.cost(12_000, 100, 4000, 7000)).as("1000 of 12,000 tokens at the usual price")
                .isEqualByComparingTo("0.001065");
        assertThat(price.cost(4000, 0, 4000, 0)).as("all of it read").isEqualByComparingTo("0.00004");
        assertThat(price.cost(4000, 0, 0, 4000)).as("all of it written").isEqualByComparingTo("0.0005");
        assertThat(price.cost(272_001, 100, 272_000, 1)).as("a long input").isEqualByComparingTo("0.00551525");
        assertThatThrownBy(() -> price.cost(9, 0, 5, 5)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("A call's input is 9 tokens, so it cannot have read 5 of them from a cache and written 5");
        assertThatThrownBy(() -> price.cost(9, 0, -1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> price.cost(9, 0, 0, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Price(BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("-1"), BigDecimal.ONE, null))
                .hasMessage("A price is a cost per million tokens read from a cache and written to it, zero or more, not -1 and 1");
        assertThatThrownBy(() -> new Price(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("-1"), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Price(BigDecimal.ONE, BigDecimal.ONE, null, BigDecimal.ONE, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Price(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** The classes compare by how sensitive they are, which routing needs (M3-3). */
    @Test
    void theDataClassesGoFromPublicToSensitive() {
        assertThat(DataClass.values()).containsExactly(DataClass.PUBLIC, DataClass.INTERNAL, DataClass.PERSONAL, DataClass.SENSITIVE);
    }

    @ParameterizedTest
    @EnumSource(DataClass.class)
    void aDataClassHasItsWireName(DataClass dataClass) {
        assertThat(DataClass.fromWireName(dataClass.wireName())).contains(dataClass);
        assertThat(dataClass.wireName()).isEqualTo(dataClass.name().toLowerCase(java.util.Locale.ROOT));
    }

    @ParameterizedTest
    @EnumSource(CheckMode.class)
    void aCheckModeHasItsWireName(CheckMode mode) {
        assertThat(CheckMode.fromWireName(mode.wireName())).contains(mode);
    }

    @ParameterizedTest
    @EnumSource(Capability.class)
    void aCapabilityHasItsWireName(Capability capability) {
        assertThat(Capability.fromWireName(capability.wireName())).contains(capability);
    }

    @Test
    void anUnknownNameIsNone() {
        assertThat(DataClass.fromWireName("secret")).isEqualTo(Optional.empty());
        assertThat(DataClass.fromWireName("PUBLIC")).isEmpty();
        assertThat(CheckMode.fromWireName("words")).isEmpty();
        assertThat(Capability.fromWireName("telepathy")).isEmpty();
        assertThat(CheckMode.SENTENCE.wireName()).isEqualTo("sentence");
        assertThat(Capability.STRUCTURED_OUTPUT.wireName()).isEqualTo("structured_output");
    }
}
