package com.example.accounting;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.accounting.ledger.LedgerReportSettingsReader;
import com.example.accounting.ledger.formula.ReportFormulaDefinition;
import com.example.accounting.reporting.internal.application.DefaultCashFlowClassificationReader;
import com.example.accounting.reporting.internal.application.DefaultReportingService;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.NamedInterface;

class ReportingReadBoundaryTest {

    private final JavaClasses readers = new ClassFileImporter().importClasses(
            DefaultReportingService.class, DefaultCashFlowClassificationReader.class,
            LedgerReportSettingsReader.class, LedgerReportSettingsReader.PublishedFormula.class,
            LedgerReportSettingsReader.CashFlowItem.class);

    @Test
    void reportingReadersUseOnlyThePublicLedgerContract() {
        noClasses().that().resideInAPackage("com.example.accounting.reporting..")
                .should().dependOnClassesThat().resideInAPackage("com.example.accounting.ledger.internal..")
                .check(readers);
    }

    @Test
    void publicReaderDoesNotLeakLedgerPersistenceTypes() {
        noClasses().that().haveNameMatching(".*LedgerReportSettingsReader(\\$.*)?")
                .should().dependOnClassesThat().resideInAPackage("com.example.accounting.ledger.internal..")
                .check(readers);
    }

    @Test
    void canonicalFormulaTypesAreAnExplicitNamedInterface() {
        NamedInterface exposed = ReportFormulaDefinition.class.getPackage().getAnnotation(NamedInterface.class);
        assertThat(exposed).isNotNull();
        assertThat(exposed.value()).contains("formula");
    }
}
