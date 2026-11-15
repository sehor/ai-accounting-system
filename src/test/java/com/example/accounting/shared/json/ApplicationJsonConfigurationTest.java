package com.example.accounting.shared.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.ledger.formula.FormulaParser;
import com.example.accounting.ledger.formula.ReportFormulaDefinition;
import com.example.accounting.ledger.formula.StandardFormulaConverter;
import com.example.accounting.shared.audit.AuditSnapshotSerializer;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

class ApplicationJsonConfigurationTest {

    @Test
    void applicationJsonPreservesExistingDateDecimalAndNullRepresentation() throws Exception {
        ObjectMapper mapper = ApplicationJsonConfiguration.newMapper();
        ObjectMapper legacy = new ObjectMapper().findAndRegisterModules();
        Snapshot value = new Snapshot(new BigDecimal("123.4500"), LocalDate.of(2026, 1, 2),
                OffsetDateTime.parse("2026-01-02T03:04:05+08:00"), null);

        assertThat(mapper.writeValueAsBytes(value)).isEqualTo(legacy.writeValueAsBytes(value));
        assertThat(mapper.readTree(mapper.writeValueAsBytes(value)).path("amount").isNumber()).isTrue();
    }

    @Test
    void springInjectsConfiguredMapperIntoFormulaAndAuditComponents() {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().addBeanPostProcessor(new BeanPostProcessor() {
                @Override
                public Object postProcessBeforeInitialization(Object bean, String name) {
                    if (name.equals(ApplicationJsonConfiguration.MAPPER_BEAN)) {
                        ((ObjectMapper) bean).enable(SerializationFeature.INDENT_OUTPUT);
                    }
                    return bean;
                }
            });
            context.register(ApplicationJsonConfiguration.class, FormulaParser.class,
                    AuditSnapshotSerializer.class, StandardFormulaConverter.class);
            context.refresh();

            FormulaParser parser = context.getBean(FormulaParser.class);
            ReportFormulaDefinition definition = parser.parse("{\"schemaVersion\":1}");
            assertThat(parser.write(definition)).contains("\n");
            assertThat(context.getBean(AuditSnapshotSerializer.class).serialize(Map.of("amount", 1)))
                    .contains("\n");
            assertThat(context.getBean(StandardFormulaConverter.class)).isNotNull();
            assertThat(context.getBeansOfType(ObjectMapper.class))
                    .containsOnlyKeys(ApplicationJsonConfiguration.MAPPER_BEAN);
        }
    }

    @Test
    void formulasIgnoreUnknownFieldsWithoutChangingSharedMapper() throws Exception {
        ObjectMapper shared = ApplicationJsonConfiguration.newMapper();
        FormulaParser parser = new FormulaParser(shared);
        String json = """
                {"schemaVersion":1,"futureRoot":true,
                 "groups":[{"key":"g","title":"Group","futureGroup":1,"lines":[]}]}
                """;

        assertThat(parser.parse(json).groups()).singleElement()
                .satisfies(group -> assertThat(group.key()).isEqualTo("g"));
        assertThat(new FormulaParser().parse(json)).isEqualTo(parser.parse(json));
        assertThat(shared.isEnabled(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)).isTrue();
        assertThatThrownBy(() -> shared.readValue(json, ReportFormulaDefinition.class))
                .isInstanceOf(com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException.class);
        assertThat(parser.readTree(json).path("futureRoot").asBoolean()).isTrue();
        assertThat(parser.parse(parser.write(parser.parse(json)))).isEqualTo(parser.parse(json));
    }

    @Test
    void auditSnapshotKeepsSameJsonAsTheSharedMapper() throws Exception {
        ObjectMapper shared = ApplicationJsonConfiguration.newMapper();
        var value = Map.of("amount", new BigDecimal("0.0100"), "values", List.of("a", "b"));
        assertThat(new AuditSnapshotSerializer(shared).serialize(value)).isEqualTo(shared.writeValueAsString(value));
    }

    record Snapshot(BigDecimal amount, LocalDate date, OffsetDateTime at, String optional) {
    }
}
