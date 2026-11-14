package com.example.accounting;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.accounting.ledger.internal.application.DefaultLedgerService;
import com.example.accounting.ledger.internal.application.LedgerPeriodCommands;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class LedgerPeriodCommandBoundaryTest {
    @Test
    void writesJoinTheExistingFacadeTransactionAndGuardsRemainLazy() {
        var names = Set.of("extendPeriods", "closePeriod", "reopenPeriod");
        var methods = Arrays.stream(LedgerPeriodCommands.class.getDeclaredMethods())
                .filter(method -> names.contains(method.getName())).toList();
        assertThat(methods).hasSize(3);
        methods.forEach(method -> {
            var annotation = method.getAnnotation(Transactional.class);
            assertThat(annotation).isNotNull();
            assertThat(annotation.propagation()).isEqualTo(Propagation.MANDATORY);
            assertThat(annotation.readOnly()).isFalse();
        });
        Arrays.stream(DefaultLedgerService.class.getDeclaredMethods()).filter(method -> names.contains(method.getName()))
                .forEach(method -> assertThat(method.getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.REQUIRED));
        assertThat(Arrays.stream(LedgerPeriodCommands.class.getDeclaredFields()).filter(field -> field.getName().equals("periodCloseGuard"))
                .map(field -> field.getType().getName())).containsExactly(ObjectProvider.class.getName());
        assertThat(Arrays.stream(DefaultLedgerService.class.getDeclaredMethods()).map(method -> method.getName()))
                .doesNotContain("changePeriod");
    }

    @Test
    void periodCommandsHaveNoFacadeOrForeignInternalDependency() {
        var classes = new ClassFileImporter().importClasses(LedgerPeriodCommands.class);
        noClasses().should().dependOnClassesThat().haveFullyQualifiedName(DefaultLedgerService.class.getName()).check(classes);
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                "com.example.accounting.periodclosing.internal..", "com.example.accounting.reporting.internal..",
                "com.example.accounting.ledger.internal.persistence..").check(classes);
    }
}
