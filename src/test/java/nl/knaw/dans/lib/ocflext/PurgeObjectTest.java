/*
 * Copyright (C) 2023 DANS - Data Archiving and Networked Services (info@dans.knaw.nl)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package nl.knaw.dans.lib.ocflext;

import io.ocfl.api.OcflRepository;
import io.ocfl.core.extension.storage.layout.config.NTupleOmitPrefixStorageLayoutConfig;
import nl.knaw.dans.layerstore.ItemRecord;
import nl.knaw.dans.layerstore.LayeredItemStore;
import nl.knaw.dans.layerstore.ZipArchiveProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static io.ocfl.api.model.ObjectVersionId.head;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests purging an OCFL object whose versions are spread over several layers, as described in DD-2409.
 */
public class PurgeObjectTest extends LayerDatabaseFixture {
    private final Path inputBaseDir = Path.of("src/test/resources/input/series001");

    private OcflRepository repo;
    private LayeredItemStore itemStore;

    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        itemStore = new LayeredItemStore.Builder()
            .database(db)
            .stagingRoot(stagingDir)
            .archiveProvider(new ZipArchiveProvider(archiveDir))
            .build();
        // Object roots like 001/001001 and 001/001002 share the parent directory 001
        repo = createRepoBuilder(createLayeredStorage(itemStore), new NTupleOmitPrefixStorageLayoutConfig().setDelimiter(":").setTupleSize(3)
            .setNumberOfTuples(1)).build();
    }

    private void putVersion(String id, String input) {
        repo.putObject(head(id), inputBaseDir.resolve(input), createVersionInfo(id + " " + input));
    }

    private List<ItemRecord> recordsUnder(String path) {
        return daoTestExtension.inTransaction(() -> db.getRecordsUnder(path));
    }

    private List<String> recordsOfLayer(long layerId) {
        return daoTestExtension.inTransaction(() -> db.getRecordsByLayerId(layerId).stream().map(ItemRecord::getPath).toList());
    }

    @Test
    public void purge_removes_an_object_with_versions_in_three_open_layers_from_all_of_them() throws Exception {
        var layer1 = itemStore.getTopLayerId();
        putVersion("urn:001001", "01");
        putVersion("urn:002001", "01");
        var layer2 = itemStore.newTopLayer();
        putVersion("urn:001001", "02");
        putVersion("urn:001002", "01");
        var layer3 = itemStore.newTopLayer();
        putVersion("urn:001001", "03");
        var objectRoot = "001/001001";
        assertThat(recordsUnder(objectRoot)).extracting(ItemRecord::getLayerId).contains(layer1, layer2, layer3);
        itemStore.reopenLayer(layer1);
        itemStore.reopenLayer(layer2);

        daoTestExtension.inTransaction(() -> repo.purgeObject("urn:001001"));

        assertThat(repo.containsObject("urn:001001")).isFalse();
        assertThat(recordsUnder(objectRoot)).isEmpty();
        for (var layerId : List.of(layer1, layer2, layer3)) {
            assertThat(stagingDir.resolve(layerId + "/" + objectRoot)).doesNotExist();
            itemStore.checkLayerItemRecords(layerId);
        }
        // The parent directory 001 became empty in layer 1 only; in layer 2 it still holds urn:001002
        assertThat(recordsOfLayer(layer1)).doesNotContain("001").contains("002/002001");
        assertThat(recordsOfLayer(layer2)).contains("001", "001/001002");
        assertThat(recordsOfLayer(layer3)).containsExactly("");
        repo.getObject(head("urn:001002"), testDir.resolve("out-001002"));
        assertThat(testDir.resolve("out-001002")).isNotEmptyDirectory();
        repo.getObject(head("urn:002001"), testDir.resolve("out-002001"));
        assertThat(testDir.resolve("out-002001")).isNotEmptyDirectory();
    }

    @Test
    public void purge_fails_and_changes_nothing_if_a_layer_with_a_version_is_not_open() throws Exception {
        var layer1 = itemStore.getTopLayerId();
        putVersion("urn:001001", "01");
        itemStore.newTopLayer();
        putVersion("urn:001001", "02");
        var recordsBefore = recordsUnder("001/001001");

        assertThatThrownBy(() -> daoTestExtension.inTransaction(() -> repo.purgeObject("urn:001001")))
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .rootCause().hasMessageContaining("not OPEN: [" + layer1 + "]");

        assertThat(recordsUnder("001/001001")).usingRecursiveFieldByFieldElementComparatorIgnoringFields("content")
            .containsExactlyInAnyOrderElementsOf(recordsBefore);
        assertThat(repo.containsObject("urn:001001")).isTrue();
    }

    @Test
    public void ocfl_operations_with_only_the_top_layer_open_still_work() throws Exception {
        putVersion("urn:001001", "01");
        itemStore.newTopLayer();
        putVersion("urn:001001", "02");
        putVersion("urn:001001", "03");
        itemStore.newTopLayer();
        putVersion("urn:001001", "04");

        assertThat(repo.describeObject("urn:001001").getVersionMap()).hasSize(4);
        repo.getObject(head("urn:001001"), testDir.resolve("out"));
        assertThat(testDir.resolve("out")).isNotEmptyDirectory();
    }
}
