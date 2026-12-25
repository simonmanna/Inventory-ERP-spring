package com.inventoryerp.kernel.approvals;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.stereotype.Component;

/**
 * Strict document types for {@code StrictApprovalsIT}, which tests the engine without any module that uses it. One type
 * per test case, because a rule applies to every document of its type.
 */
@Component
public class TestStrictApprovals implements StrictApprovals {

    /** The type of test case {@code n}, 1 to 30. */
    public static String type(int n) {
        return "strict_test_" + n;
    }

    @Override
    public Set<String> entityTypes() {
        return IntStream.rangeClosed(1, 30).mapToObj(TestStrictApprovals::type).collect(Collectors.toUnmodifiableSet());
    }
}
