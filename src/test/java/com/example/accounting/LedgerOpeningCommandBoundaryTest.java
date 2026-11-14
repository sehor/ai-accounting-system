package com.example.accounting;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.accounting.ledger.internal.application.DefaultLedgerService;
import com.example.accounting.ledger.internal.application.LedgerOpeningCommands;
import com.example.accounting.ledger.internal.domain.OpeningBalanceAmounts;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class LedgerOpeningCommandBoundaryTest {
    @Test
    void allSixOverloadsJoinTheExistingUseCaseTransaction() {
        var names = Set.of("replaceOpeningBalances", "confirmOpeningBalances", "importOpeningBalances");
        var entries = Arrays.stream(LedgerOpeningCommands.class.getDeclaredMethods())
                .filter(method -> java.lang.reflect.Modifier.isPublic(method.getModifiers()) && names.contains(method.getName())).toList();
        assertThat(entries).hasSize(6);
        entries.forEach(method -> assertThat(method.getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.MANDATORY));
        var facade = Arrays.stream(DefaultLedgerService.class.getDeclaredMethods()).filter(method -> names.contains(method.getName())).toList();
        assertThat(facade).hasSize(6);
        facade.forEach(method -> assertThat(method.getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.REQUIRED));
        assertThat(Arrays.stream(DefaultLedgerService.class.getDeclaredMethods()).map(method -> method.getName()))
                .doesNotContain("resolveOpeningDimensions", "validateOpeningBalanceLine", "csvDecimal", "money");
    }

    @Test
    void useCaseDependsOnPortsAndAmountsHaveNoDatabaseOrSpringDependency() {
        var commands = new ClassFileImporter().importClasses(LedgerOpeningCommands.class);
        noClasses().should().dependOnClassesThat().haveFullyQualifiedName(DefaultLedgerService.class.getName()).check(commands);
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                "com.example.accounting.ledger.internal.persistence..", "com.example.accounting.reporting.internal..").check(commands);
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                "org.springframework..", "java.sql..", "com.example.accounting.ledger.internal.port..")
                .check(new ClassFileImporter().importClasses(OpeningBalanceAmounts.class));
    }
}
