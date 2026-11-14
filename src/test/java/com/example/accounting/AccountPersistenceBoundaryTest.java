package com.example.accounting;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.example.accounting.ledger.internal.persistence.JdbcAccountManagementRepository;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/** Production-only static checks, with no Spring context. */
class AccountPersistenceBoundaryTest {
    private final JavaClasses ledger = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.example.accounting.ledger");

    @Test
    void consumersUseTheAccountPort() {
        noClasses().that().resideOutsideOfPackage("com.example.accounting.ledger.internal.persistence..")
                .should().dependOnClassesThat().haveFullyQualifiedName(JdbcAccountManagementRepository.class.getName())
                .check(ledger);
    }

    @Test
    void accountPortDoesNotExposeJdbcTypes() {
        noClasses().that().haveNameMatching("com\\.example\\.accounting\\.ledger\\.internal\\.port\\.AccountManagementRepository(\\$.*)?")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.example.accounting.ledger.internal.persistence..", "org.springframework.jdbc..", "java.sql..")
                .check(ledger);
    }

    @Test
    void persistencePortsDoNotExposePostgresDriverTypes() {
        noClasses().that().resideInAPackage("com.example.accounting.ledger.internal.port..")
                .should().dependOnClassesThat().resideInAPackage("org.postgresql..")
                .check(ledger);
    }
}
