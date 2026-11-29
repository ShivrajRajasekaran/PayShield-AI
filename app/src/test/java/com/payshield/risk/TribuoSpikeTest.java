package com.payshield.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tribuo.Model;
import org.tribuo.MutableDataset;
import org.tribuo.classification.Label;
import org.tribuo.classification.LabelFactory;
import org.tribuo.classification.sgd.linear.LogisticRegressionTrainer;
import org.tribuo.impl.ArrayExample;
import org.tribuo.provenance.SimpleDataSourceProvenance;

/** D1 gate: Tribuo 4.3.2 must train, protobuf-serialize and reload on the app classpath (Boot 4 BOM). */
class TribuoSpikeTest {
    private static final String[] NAMES = {"errors", "latency"};
    @TempDir Path tmp;

    @Test
    void trainSerializeReloadPredictIdentically() throws Exception {
        var factory = new LabelFactory();
        var data = new MutableDataset<Label>(new SimpleDataSourceProvenance("spike", factory), factory);
        var rnd = new SplittableRandom(42);
        for (int i = 0; i < 400; i++) {
            double latency = rnd.nextDouble(), errors = rnd.nextDouble();
            String label = latency + errors > 1.1 ? "DELAYED" : "ON_TIME";
            data.add(new ArrayExample<>(new Label(label), NAMES, new double[]{errors, latency}));
        }
        Model<Label> model = new LogisticRegressionTrainer().train(data);

        Path file = tmp.resolve("spike.tribuo");
        model.serializeToFile(file);
        Model<Label> reloaded = Model.deserializeFromFile(file).castModel(Label.class);

        var probe = new ArrayExample<>(LabelFactory.UNKNOWN_LABEL, NAMES, new double[]{0.9, 0.9});
        double before = model.predict(probe).getOutputScores().get("DELAYED").getScore();
        double after = reloaded.predict(probe).getOutputScores().get("DELAYED").getScore();

        assertThat(after).isEqualTo(before);
        assertThat(before).isGreaterThan(0.5);
    }
}
