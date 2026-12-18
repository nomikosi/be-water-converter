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
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.*;
import static com.converter.core.Formats.*;

class ProtoWorkflowTest {
    private static final String SCHEMA = """
          syntax = "proto3";
          package sample;
          option java_outer_classname = "Messages";
          message Wrong { string id = 1; }
          message Event { int32 id = 1; string name = 2; }
          """;
    private static final ConversionOptions OPTS = ConversionOptions.DEFAULTS.withProtoSchema(SCHEMA, "sample.Event");
    private static final byte[] DATA = {8, -106, 1, 18, 2, 104, 105};
    private final ConversionPipeline pipeline = new ConversionPipeline();
    private final ProtoPayloadDecoder decoder = new ProtoPayloadDecoder(new ProtoConverter());

    @ParameterizedTest
    @ValueSource(strings = {"[8, -106, 1, 18, 2, 104, 105]", "8, -106, 1, 18, 2, 104, 105",
          "byte[] data = {8, -106, 1, 18, 2, 104, 105};", "new byte[]{8, (byte)150, 1, 18, 2, 104, 105,}",
          "[8,150,1,18,2,104,105]", "{8, 150, 1, 18, 2, 104, 105}", "8,150,1,18,2,104,105"})
    void decimalInputProducesPopulatedCode(String text) throws Exception {
        assertThat(ProtoPayloadText.readsAsPayload(text)).isTrue();
        assertThat(ProtoPayloadText.bytes(text)).isEqualTo(DATA);
        assertThat(pipeline.protoJava(text, FMT_PROTO_PAYLOAD, FMT_BUILDER, OPTS))
              .contains("sample.Messages.Event.newBuilder()", ".setId(150)", ".setName(\"hi\")", ".build()");
    }

    @Test void explicitDecimalDisambiguatesHexAndChecksBounds() {
        var decimal = ProtoPayloadText.Encoding.DECIMAL;
        assertThat(ProtoPayloadText.bytes("10,20")).containsExactly(16, 32);
        assertThat(ProtoPayloadText.bytes("10,20", decimal)).containsExactly(10, 20);
        assertThat(ProtoPayloadText.bytes("-128 127 255", decimal)).containsExactly(-128, 127, -1);
        assertThat(ProtoPayloadText.bytes("[]")).isEmpty();
        for (String invalid : new String[]{"[256]", "[-129]", "[8, ,1]", "[8,1", "8;2", "9999999999999"})
            assertThatThrownBy(() -> ProtoPayloadText.bytes(invalid, decimal)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void suggestsOnlyCompatibleTypesAndReportsTies() {
        assertThat(decoder.suggest("089601", OPTS)).containsExactly("sample.Event");
        var tie = OPTS.withProtoSchema(SCHEMA + "message Other { uint32 a = 1; }", "sample.Event");
        assertThat(decoder.suggest("089601", tie)).containsExactly("sample.Event", "sample.Other");
        assertThat(decoder.suggest("08960112026869", tie)).containsExactly("sample.Event");
        assertThat(decoder.suggest("3001", tie)).isEmpty();
        assertThat(decoder.suggest("[]", tie)).isEmpty();
    }

    @Test void grpcSupportsStreamsAndGzipAndRefusesTruncatedData() throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(buffer)) { gzip.write(DATA); }
        String frame = frame(0, DATA), compressed = frame(1, buffer.toByteArray());
        String json = "{\"id\":150,\"name\":\"hi\"}";
        for (String input : new String[]{frame, compressed}) {
            assertThat(pipeline.normalizeToJson(input, FMT_PROTO_PAYLOAD, OPTS)).isEqualTo(json);
            assertThat(decoder.suggest(input, OPTS)).containsExactly("sample.Event");
            assertThat(pipeline.protoJava(input, FMT_PROTO_PAYLOAD, FMT_BUILDER, OPTS)).contains(".setId(150)");
        }
        assertThat(pipeline.normalizeToJson(frame + compressed, FMT_PROTO_PAYLOAD, OPTS))
              .isEqualTo("[" + json + "," + json + "]");
        assertThatThrownBy(() -> pipeline.protoJava(frame + compressed, FMT_PROTO_PAYLOAD, FMT_BUILDER, OPTS))
              .hasMessageContaining("one gRPC frame");
        for (String broken : new String[]{frame.substring(0, frame.length() - 2), frame + "00",
              frame(1, DATA), frame + frame(3, DATA), "00ffffffff"})
            assertThatThrownBy(() -> pipeline.normalizeToJson(broken, FMT_PROTO_PAYLOAD, OPTS))
                  .hasMessageContaining("gRPC");
    }

    private static String frame(int flag, byte[] bytes) {
        return HexFormat.of().formatHex(ByteBuffer.allocate(5 + bytes.length)
              .put((byte) flag).putInt(bytes.length).put(bytes).array());
    }

    @Test void schemaTypesComeFromDeclarationsWithoutAnExample() throws Exception {
        String schema = "message Tree { required int64 id = 1; repeated Tree children = 2; optional bool class = 3; }";
        assertThat(pipeline.protoJava(schema, FMT_PROTO, FMT_SCHEMA_POJO, ConversionOptions.DEFAULTS))
              .contains("Long id;", "java.util.List<Root> children;", "Boolean _class;", "required");
        assertThatThrownBy(() -> pipeline.protoJava("0801", FMT_PROTO_PAYLOAD, FMT_BUILDER, ConversionOptions.DEFAULTS))
              .hasMessageContaining("Choose a .proto");
        assertThatThrownBy(() -> pipeline.protoJava("0801", FMT_PROTO_PAYLOAD, FMT_BUILDER, OPTS.withFilterPath("id")))
              .hasMessageContaining("filter");
    }
}
