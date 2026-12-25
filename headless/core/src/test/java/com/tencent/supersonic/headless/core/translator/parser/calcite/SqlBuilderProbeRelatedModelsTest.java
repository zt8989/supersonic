package com.tencent.supersonic.headless.core.translator.parser.calcite;

import com.tencent.supersonic.headless.api.pojo.response.DatabaseResp;
import com.tencent.supersonic.headless.api.pojo.response.ModelResp;
import com.tencent.supersonic.headless.core.pojo.JoinRelation;
import com.tencent.supersonic.headless.core.pojo.Ontology;
import org.apache.commons.lang3.tuple.Triple;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Tests for the best-effort join-graph probe in {@link SqlBuilder}. */
class SqlBuilderProbeRelatedModelsTest {

    private SqlBuilder sqlBuilder() {
        Ontology ontology = new Ontology();
        DatabaseResp database = new DatabaseResp();
        database.setType("mysql");
        ontology.setDatabase(database);
        S2CalciteSchema schema =
                S2CalciteSchema.builder().schemaKey("test").ontology(ontology).build();
        return new SqlBuilder(schema);
    }

    private ModelResp model(String name) {
        ModelResp modelResp = new ModelResp();
        modelResp.setName(name);
        return modelResp;
    }

    private Ontology ontology(List<JoinRelation> joinRelations, ModelResp... models) {
        Ontology ontology = new Ontology();
        for (ModelResp model : models) {
            ontology.getModelMap().put(model.getName(), model);
        }
        ontology.setJoinRelations(joinRelations);
        return ontology;
    }

    private JoinRelation join(String left, String right) {
        return JoinRelation.builder().left(left).right(right).joinType("inner")
                .joinCondition(
                        Collections.singletonList(Triple.of(left + ".id", "=", right + ".id")))
                .build();
    }

    private Set<ModelResp> models(String... names) {
        return Arrays.stream(names).map(this::model)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    @Test
    void testQueryModelNotInJoinGraphShouldFallback() {
        // join graph only contains modelC - modelD, but the query touches modelA and modelC
        Ontology ontology =
                ontology(new ArrayList<>(Collections.singletonList(join("modelC", "modelD"))),
                        model("modelA"), model("modelC"));
        Set<ModelResp> dataModels = models("modelA", "modelC");

        Set<ModelResp> result = sqlBuilder().probeRelatedModels(dataModels, ontology);

        Assertions.assertEquals(new HashSet<>(dataModels), new HashSet<>(result));
    }

    @Test
    void testNoPathBetweenModelsShouldFallback() {
        // two disconnected join pairs: A-B and C-D, query touches A and C
        List<JoinRelation> joinRelations =
                new ArrayList<>(Arrays.asList(join("modelA", "modelB"), join("modelC", "modelD")));
        Ontology ontology = ontology(joinRelations, model("modelA"), model("modelC"));
        Set<ModelResp> dataModels = models("modelA", "modelC");

        Set<ModelResp> result = sqlBuilder().probeRelatedModels(dataModels, ontology);

        Assertions.assertEquals(new HashSet<>(dataModels), new HashSet<>(result));
    }

    @Test
    void testPathFoundShouldReturnPathModels() {
        List<JoinRelation> joinRelations =
                new ArrayList<>(Arrays.asList(join("modelA", "modelB"), join("modelB", "modelC")));
        Ontology ontology =
                ontology(joinRelations, model("modelA"), model("modelB"), model("modelC"));
        Set<ModelResp> dataModels = models("modelA", "modelB", "modelC");

        Set<ModelResp> result = sqlBuilder().probeRelatedModels(dataModels, ontology);

        Assertions.assertEquals(new HashSet<>(Arrays.asList("modelA", "modelB", "modelC")),
                result.stream().map(ModelResp::getName).collect(Collectors.toSet()));
    }

    @Test
    void testNullPathShouldNotThrow() {
        // single join A-B, query touches A and B: the loop with queryModels of size 2 gets a path;
        // here we ensure isGraphPathContainsAll(null, ...) does not NPE through a disconnected
        // graph where getPath returns null
        List<JoinRelation> joinRelations =
                new ArrayList<>(Arrays.asList(join("modelA", "modelB"), join("modelC", "modelD")));
        Ontology ontology =
                ontology(joinRelations, model("modelA"), model("modelB"), model("modelC"));
        Set<ModelResp> dataModels = models("modelA", "modelC");

        Assertions.assertDoesNotThrow(() -> sqlBuilder().probeRelatedModels(dataModels, ontology));
    }
}
