package com.inventoryerp.performance.spi;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Whose results are measured. A record counts once per owner, also when two people of the owner share it (ORG-6).
 *
 * @param key how the caller recognises the answer
 * @param wholeCompany everything, also what belongs to nobody (SRC-5); {@code people} is empty then
 */
public record KpiOwner(String key, boolean wholeCompany, List<Person> people) {

    /** An employee, with their login when they have one. Sales and purchasing know users, HR knows employees. */
    public record Person(String employeeId, String userId) {}

    public static KpiOwner company(String key) {
        return new KpiOwner(key, true, List.of());
    }

    public static KpiOwner of(String key, List<Person> people) {
        return new KpiOwner(key, false, List.copyOf(people));
    }

    public Set<String> userIds() {
        return people.stream().map(Person::userId).filter(java.util.Objects::nonNull).collect(Collectors.toSet());
    }

    public Set<String> employeeIds() {
        return people.stream().map(Person::employeeId).filter(java.util.Objects::nonNull).collect(Collectors.toSet());
    }
}
