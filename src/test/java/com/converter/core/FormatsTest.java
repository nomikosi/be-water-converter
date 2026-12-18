/*
 * Copyright (c) 2026 Nomikosi Consulting
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.converter.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.*;

class FormatsTest {
    @ParameterizedTest
    @CsvSource({"INPUT.JSON,JSON", "config.YML,YAML", "config.yaml,YAML", "data.csv,CSV",
          "settings.toml,TOML", "schema.proto,Protobuf", "document.xml,XML"})
    void recognizesInputAliasesAndCase(String file, String expected) {
        assertThat(Formats.inputForFileName(file)).isEqualTo(expected);
    }

    @Test void generatedFilesCannotBeOfferedAsInput() {
        assertThat(Formats.inputNames()).doesNotContain("Java POJO", "Kotlin", "JSON Schema");
        assertThat(Formats.inputForFileName("Root.java")).isNull();
        assertThat(Formats.inputForFileName("Root.kt")).isNull();
        assertThat(Formats.inputForFileName("schema.json")).isEqualTo("JSON");
        assertThat(Formats.outputsFor("Kotlin")).isEmpty();
        assertThat(Formats.outputsFor("unknown")).isEmpty();
        assertThat(Formats.inputNames()).doesNotContain("TypeScript", "Dart", "Go", "Python", "Rust");
        for (String file : new String[]{"root.ts", "root.dart", "root.go", "root.py", "root.rs"})
            assertThat(Formats.inputForFileName(file)).as(file).isNull();
    }

    @Test void generatedSourcesAreNamedAfterTheirSource() {
        assertThat(ConversionFileNames.nameFor("config.json", "TypeScript")).isEqualTo("config.ts");
        assertThat(ConversionFileNames.nameFor("config.yaml", "Go")).isEqualTo("config.go");
        assertThat(ConversionFileNames.nameFor(null, "Rust")).isEqualTo("converted.rs");
        assertThat(ConversionFileNames.nameFor(null, "Python")).isEqualTo("converted.py");
        assertThat(ConversionFileNames.nameFor("a.json", "Dart")).isEqualTo("a.dart");
    }

    @Test void everyAdvertisedTargetCanRenderAndHasAnExportName() throws Exception {
        var pipeline = new ConversionPipeline();
        // A payload is written against a schema, which the defaults do not hold.
        ConversionOptions withSchema = ConversionOptions.DEFAULTS.withProtoSchema(
              "syntax = \"proto3\";\nmessage P { string name = 1; int32 age = 2; }", "P");
        for (String target : Formats.outputNames()) {
            if (target.equals(Formats.FMT_BUILDER) || target.equals(Formats.FMT_SCHEMA_POJO)) {
                assertThat(pipeline.protoJava("1024", Formats.FMT_PROTO_PAYLOAD, target,
                      withSchema.withProtoFileName("sample.proto"))).contains("class ");
                continue;
            }
            assertThat(pipeline.renderFromJson("{\"name\":\"Ada\",\"age\":36}", target,
                  target.equals(Formats.FMT_PROTO_PAYLOAD) ? withSchema : ConversionOptions.DEFAULTS))
                  .as(target).isNotBlank();
            assertThat(ConversionFileNames.nameFor("example.json", target))
                  .endsWith("." + Formats.named(target).extension());
        }
        for (String input : Formats.inputNames()) {
            // Every output but the input itself, when the input is one.
            var targets = java.util.List.of(Formats.outputsFor(input));
            assertThat(targets).doesNotContain(input);
            assertThat(targets.contains(Formats.FMT_BUILDER)).isEqualTo(input.equals(Formats.FMT_PROTO_PAYLOAD));
            assertThat(targets.contains(Formats.FMT_SCHEMA_POJO)).isEqualTo(input.equals(Formats.FMT_PROTO)
                  || input.equals(Formats.FMT_PROTO_PAYLOAD));
            assertThat(targets).hasSize(Formats.outputNames().length - 1
                  - (input.equals(Formats.FMT_PROTO_PAYLOAD) ? 0 : input.equals(Formats.FMT_PROTO) ? 1 : 2));
        }
    }

    @Test void binaryFilesAreReadAsPayloadsButTheOutputIsText() {
        String payload = Formats.FMT_PROTO_PAYLOAD;
        assertThat(Formats.isInput(payload)).isTrue();
        assertThat(Formats.isOutput(payload)).isTrue();
        assertThat(Formats.inputNames()).contains(payload);
        assertThat(Formats.outputNames()).contains(payload);
        assertThat(Formats.outputsFor(payload)).doesNotContain(payload).hasSize(Formats.outputNames().length - 1);
        // Pasted as text, never opened as a file: no extension leads to it.
        assertThat(Formats.named(payload).extensions()).isEmpty();
        assertThat(Formats.named(payload).extension()).isEqualTo("txt");
        assertThat(Formats.inputForFileName("message.bin")).isEqualTo(payload);
        assertThat(Formats.inputForFileName("message.PB")).isEqualTo(payload);
        assertThat(Formats.inputForFileName("payload.txt")).isNull();
    }

    @Test void unknownNamesHaveNoInputCapability() {
        assertThat(Formats.inputForFileName(null)).isNull();
        assertThat(Formats.inputForFileName("README")).isNull();
        assertThat(Formats.isInput(null)).isFalse();
        assertThat(Formats.isInput("unknown")).isFalse();
        assertThat(ConversionFileNames.extensionFor("unknown")).isEqualTo("txt");
    }
}
