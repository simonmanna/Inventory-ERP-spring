package com.inventoryerp.decision;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleNameEndingWith;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleNameStartingWith;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ADR-S107 DC-RULE-1: the Decision Center never posts, never moves stock, never records a payment and never writes
 * another module's rows through its repositories. Drafts in other modules go through their services, named here one by
 * one when a phase adds them.
 */
class DecisionIsolationTest {

    private static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages("com.inventoryerp");

    @Test
    @DisplayName("decision classes do not depend on posting, stock, payment or lineage writers")
    void noWriters() {
        noClasses().that().resideInAPackage("com.inventoryerp.decision..")
                .should().dependOnClassesThat().haveFullyQualifiedName(
                        "com.inventoryerp.accounting.application.PostingService")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(
                        "com.inventoryerp.accounting.application.JournalEntryService")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(
                        "com.inventoryerp.inventory.application.StockService")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(
                        "com.inventoryerp.inventory.application.StockPostingService")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(
                        "com.inventoryerp.inventory.application.CostLineageService")
                .orShould().dependOnClassesThat(simpleNameStartingWith("Payment")
                        .and(resideOutsideOfPackage("com.inventoryerp.decision..")))
                .check(CLASSES);
    }

    @Test
    @DisplayName("decision classes use no repository of another module")
    void noForeignRepositories() {
        noClasses().that().resideInAPackage("com.inventoryerp.decision..")
                .should().dependOnClassesThat(simpleNameEndingWith("Repository")
                        .and(resideOutsideOfPackage("com.inventoryerp.decision..")))
                .check(CLASSES);
    }

    @Test
    @DisplayName("DC-BUD-1: decision only creates draft budgets: never approves, reopens, changes or removes one")
    void draftBudgetsOnly() {
        com.tngtech.archunit.base.DescribedPredicate<com.tngtech.archunit.core.domain.JavaMethodCall> change =
                com.tngtech.archunit.base.DescribedPredicate.describe("a BudgetService call other than create",
                        c -> c.getTargetOwner().getFullName().equals(
                                "com.inventoryerp.accounting.application.BudgetService")
                                && !c.getName().equals("create"));
        noClasses().that().resideInAPackage("com.inventoryerp.decision..").should().callMethodWhere(change)
                .check(CLASSES);
    }

    @Test
    @DisplayName("DC-DEM-6: decision only creates draft purchase requests: never submits, approves or converts one")
    void draftRequisitionsOnly() {
        com.tngtech.archunit.base.DescribedPredicate<com.tngtech.archunit.core.domain.JavaMethodCall> change =
                com.tngtech.archunit.base.DescribedPredicate.describe("a PurchaseRequestsService call other than"
                        + " create", c -> c.getTargetOwner().getFullName().equals(
                                "com.inventoryerp.procurement.application.PurchaseRequestsService")
                                && !c.getName().equals("create"));
        noClasses().that().resideInAPackage("com.inventoryerp.decision..").should().callMethodWhere(change)
                .check(CLASSES);
    }
}
