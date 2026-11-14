package com.example.accounting;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.accounting.ledger.LedgerReportFormulaLifecycle;
import com.example.accounting.ledger.internal.application.DefaultLedgerReportFormulaLifecycle;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Static contract checks only: no Spring context or database connection. */
class ReportFormulaLifecycleBoundaryTest {
    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS).importPackages(
            "com.example.accounting.ledger", "com.example.accounting.reporting");

    @Test
    void allReportingCodeUsesPublicLedgerBoundaries() {
        noClasses().that().resideInAPackage("com.example.accounting.reporting..")
                .should().dependOnClassesThat().resideInAPackage("com.example.accounting.ledger.internal..")
                .check(classes);
    }

    @Test
    void ledgerDoesNotDependBackOnReporting() {
        noClasses().that().resideInAPackage("com.example.accounting.ledger..")
                .should().dependOnClassesThat().resideInAPackage("com.example.accounting.reporting..")
                .check(classes);
    }

    @Test
    void publicLifecycleDoesNotExposePersistenceOrReportingTypes() {
        noClasses().that().haveNameMatching("com\\.example\\.accounting\\.ledger\\.LedgerReportFormulaLifecycle(\\$.*)?")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.example.accounting.ledger.internal..", "com.example.accounting.reporting..")
                .check(classes);
        assertThat(Arrays.stream(LedgerReportFormulaLifecycle.class.getDeclaredClasses())
                .filter(Class::isRecord).flatMap(type -> Arrays.stream(type.getRecordComponents()))
                .map(component -> component.getName()))
                .doesNotContain("id", "formulaId", "revisionId", "snapshotId");
    }

    @Test
    void everyWriteRequiresTheExistingUseCaseTransaction() {
        var writes = Set.of("createDraft", "saveDraft", "discardDraft", "resetDraft", "preview", "publish", "rollback");
        var methods = Arrays.stream(DefaultLedgerReportFormulaLifecycle.class.getDeclaredMethods())
                .filter(method -> writes.contains(method.getName())).toList();
        assertThat(methods).hasSize(writes.size());
        methods.forEach(method -> {
            Transactional transaction = method.getAnnotation(Transactional.class);
            assertThat(transaction).as(method.getName()).isNotNull();
            assertThat(transaction.propagation()).as(method.getName()).isEqualTo(Propagation.MANDATORY);
            assertThat(transaction.readOnly()).isFalse();
        });
    }
}
