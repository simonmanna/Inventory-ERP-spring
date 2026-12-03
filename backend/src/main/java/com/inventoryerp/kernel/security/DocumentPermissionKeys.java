package com.inventoryerp.kernel.security;

import java.util.List;
import java.util.Set;

/**
 * Document-engine permission keys ({@code <base>:<type>:<action>}, {@code <base>:<category>:<action>} and
 * {@code <base>:<action>}) that roles may hold besides the fixed catalog: the engine resolves them per registered
 * document type (see {@code DmsRules.resolveKey}). Implemented by the documents module from its type registry, so the
 * role editor can accept and offer them without depending on that module.
 */
public interface DocumentPermissionKeys {

    /** One group of the role editor's permission matrix. */
    record Group(String resource, List<String> keys) {}

    /** Every key a role may hold for the registered document types (shown or not). */
    Set<String> all();

    /** The keys offered in the role editor, grouped by document type, by category and for any type. */
    List<Group> groups();
}
