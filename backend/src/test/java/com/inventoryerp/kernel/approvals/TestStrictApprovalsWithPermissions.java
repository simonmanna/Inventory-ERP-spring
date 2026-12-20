package com.inventoryerp.kernel.approvals;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.stereotype.Component;

/** Strict document types whose module also names the two permissions of {@link StrictApprovals}. */
@Component
public class TestStrictApprovalsWithPermissions implements StrictApprovals {

    /** Not in the catalogue: no role of the suite holds them by accident. */
    public static final String DECIDES_ALL = "strict_test:decide_all";
    public static final String DECIDES_OWN = "strict_test:decide_own";

    /** The type of test case {@code n}, 1 to 10. */
    public static String permitted(int n) {
        return "strict_permitted_" + n;
    }

    @Override
    public Set<String> entityTypes() {
        return IntStream.rangeClosed(1, 10).mapToObj(TestStrictApprovalsWithPermissions::permitted)
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public String decidesAll() {
        return DECIDES_ALL;
    }

    @Override
    public String decidesOwn() {
        return DECIDES_OWN;
    }
}
