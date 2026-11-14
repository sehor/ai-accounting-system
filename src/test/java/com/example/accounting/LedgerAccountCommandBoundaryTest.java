package com.example.accounting;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.accounting.ledger.internal.application.DefaultLedgerService;
import com.example.accounting.ledger.internal.application.LedgerAccountCommands;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class LedgerAccountCommandBoundaryTest {
    private static final Set<String> COMMANDS = Set.of("createAccount", "updateAccount", "overwriteAccount",
            "deleteAccount", "updateAccountCodeRule", "ensureAgentAccount");

    @Test
    void commandsRequireTheFacadeTransaction() {
        var entries = Arrays.stream(LedgerAccountCommands.class.getDeclaredMethods())
                .filter(method -> java.lang.reflect.Modifier.isPublic(method.getModifiers())).toList();
        assertThat(entries.stream().map(method -> method.getName())).containsExactlyInAnyOrderElementsOf(COMMANDS);
        entries.forEach(method -> {
            Transactional annotation = method.getAnnotation(Transactional.class);
            assertThat(annotation).as(method.getName()).isNotNull();
            assertThat(annotation.propagation()).isEqualTo(Propagation.MANDATORY);
            assertThat(annotation.readOnly()).isFalse();
        });
        Arrays.stream(DefaultLedgerService.class.getDeclaredMethods())
                .filter(method -> COMMANDS.contains(method.getName())).forEach(method -> {
                    Transactional annotation = method.getAnnotation(Transactional.class);
                    assertThat(annotation).as(method.getName()).isNotNull();
                    assertThat(annotation.propagation()).isEqualTo(Propagation.REQUIRED);
                    assertThat(annotation.readOnly()).isFalse();
                });
    }

    @Test
    void commandsDoNotDependOnTheFacadeOrOtherLedgerWorkflows() {
        var classes = new ClassFileImporter().importClasses(LedgerAccountCommands.class);
        noClasses().should().dependOnClassesThat().haveFullyQualifiedName(DefaultLedgerService.class.getName())
                .check(classes);
        noClasses().should().dependOnClassesThat().resideInAnyPackage(
                "com.example.accounting.reporting..", "com.example.accounting.identity..",
                "com.example.accounting.ledger.internal.persistence..")
                .check(classes);
        assertThat(Arrays.stream(DefaultLedgerService.class.getDeclaredMethods()).map(method -> method.getName()))
                .doesNotContain("resolveParent", "resolveStandardAccountKey", "validateAccountValues");
    }
}
