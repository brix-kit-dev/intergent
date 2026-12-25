package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.core.tenancy.api.ApiKeys;
import aie.core.tenancy.api.SiteKeys;
import aie.core.tenancy.internal.DatabaseApiKeyLookup;
import aie.core.tenancy.internal.DatabaseLowerTenants;
import aie.core.tenancy.internal.DatabaseSiteKeyLookup;
import aie.ports.DatabasePort;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Each kind of lookup that a request begins with has a name of its own, and so a line of its own for a connection (point
 * 112). Under one name, a lock on the site keys or a flood of false ones would keep the requests with server keys waiting.
 */
class LookupLinesTest {

    @Test
    void eachKindOfLookupHasANameOfItsOwn() {
        List<String> names = new ArrayList<>();
        DatabasePort empty = (DatabasePort) Proxy.newProxyInstance(DatabasePort.class.getClassLoader(),
                new Class<?>[] {DatabasePort.class}, (proxy, method, arguments) -> {
                    assertThat(method.getName()).isEqualTo("inSystemTx");
                    names.add((String) arguments[0]);
                    return List.of();
                });

        new DatabaseApiKeyLookup(empty).find(ApiKeys.issue("test", "jp1"));
        new DatabaseSiteKeyLookup(empty).check(SiteKeys.issue("test", "jp1"), "https://shop.example");
        new DatabaseLowerTenants(empty).actFor(new Owner("key_a", "ten_a", "app_a"), "test", "ten_lower");

        assertThat(names).containsExactly("server keys", "site keys", "lower tenants");
    }
}
