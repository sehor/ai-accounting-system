package com.example.accounting;

import static org.assertj.core.api.Assertions.assertThat;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.example.accounting.agent.AccountingExperienceService;
import com.example.accounting.audit.AuditService;
import com.example.accounting.documents.DocumentService;
import com.example.accounting.documents.ExtractionService;
import com.example.accounting.documents.JobService;
import com.example.accounting.identity.IdentityService;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.ledger.AccountExchangeService;
import com.example.accounting.ledger.internal.application.AccountWorkbookParser;
import com.example.accounting.ledger.internal.application.AccountImportPreflight;
import com.example.accounting.ledger.internal.application.AccountImportDecisions;
import com.example.accounting.ledger.internal.application.AccountImportCommit;
import com.example.accounting.ledger.internal.domain.AccountCodeRuleInference;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.example.accounting.reporting.ReportingService;
import com.example.accounting.voucher.VoucherService;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.stereotype.Service;

class AccountingArchitectureTest {

    @Test
    void accountImportCommitUsesPersistencePorts() {
        noClasses().that().haveFullyQualifiedName(AccountImportCommit.class.getName())
                .should().dependOnClassesThat().resideInAPackage(
                        "com.example.accounting.ledger.internal.persistence..")
                .check(new ClassFileImporter().importClasses(AccountImportCommit.class));
    }

    @Test
    void accountImportDecisionsUseThePersistencePortWithoutFacadeDependency() {
        var classes = new ClassFileImporter().importClasses(AccountImportDecisions.class);
        noClasses().that().haveFullyQualifiedName(AccountImportDecisions.class.getName())
                .should().dependOnClassesThat().resideInAPackage(
                        "com.example.accounting.ledger.internal.persistence..")
                .check(classes);
        noClasses().that().haveFullyQualifiedName(AccountImportDecisions.class.getName())
                .should().dependOnClassesThat().haveNameMatching(
                        "com\\.example\\.accounting\\.ledger\\.AccountExchangeService(\\$.*)?")
                .check(classes);
    }

    @Test
    void accountImportPreflightUsesSnapshotsInsteadOfPersistenceOrUseCaseServices() {
        var classes = new ClassFileImporter().importClasses(AccountImportPreflight.class);
        noClasses().that().haveFullyQualifiedName(AccountImportPreflight.class.getName())
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.example.accounting.ledger.internal.persistence..",
                        "com.example.accounting.ledger.internal.port..")
                .check(classes);
        noClasses().that().haveFullyQualifiedName(AccountImportPreflight.class.getName())
                .should().dependOnClassesThat().haveNameMatching(
                        "com\\.example\\.accounting\\.ledger\\.(AccountExchangeService(\\$.*)?|LedgerService|LedgerAccessService)")
                .check(classes);
    }

    @Test
    void accountCodeRuleInferenceHasNoApplicationOrPersistenceDependency() {
        noClasses().that().haveFullyQualifiedName(AccountCodeRuleInference.class.getName())
                .should().dependOnClassesThat().resideInAnyPackage(
                        "org.springframework..",
                        "com.example.accounting.ledger.internal.application..",
                        "com.example.accounting.ledger.internal.persistence..",
                        "com.example.accounting.ledger.internal.port..")
                .check(new ClassFileImporter().importClasses(AccountCodeRuleInference.class));
    }

    @Test
    void accountWorkbookParsingDoesNotDependOnPersistence() {
        noClasses().that().haveFullyQualifiedName(AccountWorkbookParser.class.getName())
                .should().dependOnClassesThat().resideInAnyPackage(
                        "com.example.accounting.ledger.internal.persistence..",
                        "com.example.accounting.ledger.internal.port..")
                .check(new ClassFileImporter().importClasses(AccountWorkbookParser.class));
        noClasses().that().haveFullyQualifiedName(AccountWorkbookParser.class.getName())
                .should().dependOnClassesThat().haveNameMatching(
                        "com\\.example\\.accounting\\.ledger\\.AccountExchangeService(\\$.*)?")
                .check(new ClassFileImporter().importClasses(AccountWorkbookParser.class));
    }

    @Test
    void accountExchangeDependsOnPersistencePorts() {
        noClasses().that().haveFullyQualifiedName(AccountExchangeService.class.getName())
                .should().dependOnClassesThat()
                .resideInAPackage("com.example.accounting.ledger.internal.persistence..")
                .check(new ClassFileImporter().importClasses(AccountExchangeService.class));
    }

    @Test
    void applicationServicesExposeInterfaces() {
        assertThat(List.of(
                IdentityService.class,
                AccountingExperienceService.class,
                LedgerService.class,
                VoucherService.class,
                ReportingService.class,
                DocumentService.class,
                ExtractionService.class,
                JobService.class,
                AuditService.class))
                .allSatisfy(type -> assertThat(type).isInterface());
    }

    @Test
    void servicesDoNotDependDirectlyOnJdbc() throws ClassNotFoundException {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Service.class));

        for (var bean : scanner.findCandidateComponents("com.example.accounting")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            assertThat(type.getDeclaredFields())
                    .as("%s must use a repository port instead of JDBC", type.getName())
                    .noneSatisfy(field -> assertThat(JdbcOperations.class)
                            .isAssignableFrom(field.getType()));
        }
    }

    @Test
    void voucherFactsHaveOwnedWriteBoundariesAndProjectionCannotBeNoop() throws IOException {
        Path root = Path.of("src/main/java");
        try (var files = Files.walk(root)) {
            List<Path> javaFiles = files.filter(path -> path.toString().endsWith(".java")).toList();
            for (Path file : javaFiles) {
                String source = Files.readString(file).toLowerCase(java.util.Locale.ROOT);
                String factSource = source;
                if (file.getFileName().toString().equals("JdbcVoucherRenumberRepository.java")) {
                    // Renumbering owns only these two metadata updates, never amounts, lines or status.
                    factSource = factSource.replaceAll(
                            "update\\s+voucher\\s+set\\s+voucher_number = \\?\\s+where ledger_id = \\? and id = \\?", "");
                    factSource = factSource.replaceAll(
                            "update\\s+voucher\\s+set\\s+voucher_number = \\?, updated_by = \\?, updated_at = now\\(\\),"
                                    + "\\s+version = version \\+ 1, current_revision = current_revision \\+ 1"
                                    + "\\s+where ledger_id = \\? and id = \\?", "");
                }
                boolean writesVoucherFacts = java.util.regex.Pattern.compile(
                        "(insert\\s+into\\s+voucher(_line)?\\s*\\(|"
                                + "update\\s+voucher(_line)?\\s+set|"
                                + "delete\\s+from\\s+voucher(_line)?\\s+where)",
                        java.util.regex.Pattern.DOTALL).matcher(factSource).find();
                if (writesVoucherFacts) {
                    assertThat(file.getFileName().toString())
                            .as("voucher facts must only be written by the voucher repository")
                            .isEqualTo("JdbcVoucherRepository.java");
                }
                assertThat(source).doesNotContain("noopbalanceprojection");
            }
        }
    }
}
