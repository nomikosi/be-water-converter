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
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static com.converter.core.TestProcesses.*;

/** Compile a real producer and then compile and run the converter's Java against the same schema. */
class ProtoJavaRoundTripTest {
    @TempDir Path dir;

    @Test void generatedBuilderReconstructsTheActualProtocObject() throws Exception {
        String schema = """
              syntax = "proto3";
              package wire;
              option java_package = "example";
              import "detail.proto";
              message Event {
                int32 id = 1;
                string display_name = 2;
                repeated sint64 scores = 3;
                map<string, Detail> details = 4;
                bytes data = 5;
                enum Status { UNKNOWN = 0; READY = 1; }
                Status status = 6;
                oneof target { string path = 7; int32 number = 8; }
                optional bool enabled = 9;
                uint64 unsigned_id = 10;
                string absent = 11;
                Event parent = 12;
              }
              """;
        String detail = """
              syntax = "proto3";
              package wire;
              option java_multiple_files = true;
              option java_package = "external";
              message Detail { double price = 1; }
              """;
        Path source = Files.writeString(dir.resolve("event.proto"), schema);
        Files.writeString(dir.resolve("detail.proto"), detail);
        Path compiler = Files.copy(Path.of(configured("bewater.protoc")),
              dir.resolve(Toolchains.WINDOWS ? "protoc.exe" : "protoc"));
        assertThat(compiler.toFile().setExecutable(true)).isTrue();
        var result = Toolchains.run(dir, Duration.ofSeconds(60), Map.of(), List.of(compiler.toString(),
              "--proto_path=.", "--java_out=.", "event.proto", "detail.proto"));
        assertThat(result.exitCode()).as(result.output()).isZero();

        Files.writeString(dir.resolve("Producer.java"), """
              import example.EventOuterClass.Event;
              import java.nio.file.*;
              class Producer {
                  public static void main(String[] args) throws Exception {
                      var original = Event.newBuilder().setId(150).setDisplayName("Ada\\n\\"B\\"")
                          .addScores(-42L).addScores(Long.MAX_VALUE)
                          .putDetails("a", external.Detail.newBuilder().setPrice(1.25).build())
                          .setData(com.google.protobuf.ByteString.copyFrom(new byte[]{-1,0,1}))
                          .setStatus(Event.Status.READY).setNumber(0).setEnabled(false).setUnsignedId(-1L)
                          .setParent(Event.newBuilder().setId(3)).build();
                      Files.write(Path.of(args[0]), original.toByteArray());
                  }
              }
              """);
        String cp = dir + File.pathSeparator + configured("bewater.protobuf");
        var javac = new ArrayList<>(List.of("-classpath", cp, "-d", dir.toString(), "-encoding", "UTF-8"));
        try (var files = Files.walk(dir)) {
            files.filter(path -> path.toString().endsWith(".java")).forEach(path -> javac.add(path.toString()));
        }
        run(dir, configured("bewater.javac"), javac);
        Path binary = dir.resolve("message.pb");
        run(dir, javaExecutable(), List.of("-classpath", cp, "Producer", binary.toString()));
        byte[] bytes = Files.readAllBytes(binary);
        var imports = ProtoImports.collect(source, schema, new ProtoConverter());
        var opts = ConversionOptions.DEFAULTS.withProtoSchema(schema, "wire.Event", imports.files())
              .withProtoFileName(source.getFileName().toString());
        var pipeline = new ConversionPipeline();
        String builder = pipeline.protoJava(Arrays.toString(bytes), Formats.FMT_PROTO_PAYLOAD, Formats.FMT_BUILDER, opts);
        assertThat(builder).contains(".setId(150)", ".setDisplayName(", ".addScores(", ".putDetails(",
              ".setEnabled(false)", ".setNumber(0)", ".setStatus(example.EventOuterClass.Event.Status.READY)");
        String pojo = pipeline.protoJava("", Formats.FMT_PROTO_PAYLOAD, Formats.FMT_SCHEMA_POJO, opts);
        assertThat(pojo).contains("String absent;", "Root parent;", "java.math.BigInteger unsigned_id;",
              "java.util.Map<String, Detail>", "enum Status", "byte[] data;");
        byte[] extra = Arrays.copyOf(bytes, bytes.length + 2);
        extra[bytes.length] = 120; // unknown field 15
        extra[bytes.length + 1] = 1;
        String fallback = pipeline.protoJava(Arrays.toString(extra), Formats.FMT_PROTO_PAYLOAD, Formats.FMT_BUILDER, opts);
        assertThat(fallback).contains(".mergeFrom(");
        Path unknown = Files.write(dir.resolve("extra.bin"), extra);
        var compile = new ArrayList<>(List.of("-classpath", cp, "-d", dir.toString(), "-encoding", "UTF-8"));
        compile.add(Files.writeString(dir.resolve("Root.java"), pojo).toString());
        compile.add(Files.writeString(dir.resolve("BuildMessage.java"), builder).toString());
        compile.add(Files.writeString(dir.resolve("BuildExtra.java"), fallback.replace("class BuildMessage", "class BuildExtra")).toString());
        compile.add(Files.writeString(dir.resolve("Check.java"), """
              import example.EventOuterClass.Event;
              import java.nio.file.*;
              class Check {
                  public static void main(String[] args) throws Exception {
                      if (!BuildMessage.build().equals(Event.parseFrom(Files.readAllBytes(Path.of(args[0])))))
                          throw new AssertionError("Builder changed the message");
                      if (!BuildExtra.build().equals(Event.parseFrom(Files.readAllBytes(Path.of(args[1])))))
                          throw new AssertionError("Lost unknown fields");
                  }
              }
              """).toString());
        run(dir, configured("bewater.javac"), compile);
        run(dir, javaExecutable(), List.of("-classpath", cp, "Check", binary.toString(), unknown.toString()));
    }
}
