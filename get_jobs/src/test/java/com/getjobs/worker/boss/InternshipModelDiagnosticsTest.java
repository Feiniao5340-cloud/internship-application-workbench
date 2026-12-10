package com.getjobs.worker.boss;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;
class InternshipModelDiagnosticsTest {
 @TempDir Path directory;
 @Test void classifiesActualFailuresWithoutExposingPrivateErrorText() {
  assertTrue(InternshipModel.processFailure("ERROR: Reconnecting... 5/5",1).contains("网络"));
  assertTrue(InternshipModel.processFailure("HTTP 429 usage limit reached secret-user@example.test",1).contains("额度"));
  assertTrue(InternshipModel.processFailure("401 Unauthorized token expired private-token",1).contains("登录失效"));
  assertTrue(InternshipModel.processFailure("stream disconnected TLS unexpected EOF private-resume",1).contains("网络"));
  assertFalse(InternshipModel.processFailure("some error private-resume secret-user@example.test",7).contains("private-resume"));
  assertTrue(InternshipModel.processFailure("some error",7).contains("退出码7"));
 }
 @Test void diagnosticsReadOnlyTheBoundedTail() throws Exception {
  Path file=directory.resolve("stderr.txt");Files.writeString(file,"x".repeat(20000)+"EOF");
  String tail=InternshipModel.readErrorTail(file);assertEquals(16384,tail.length());assertTrue(tail.endsWith("EOF"));
 }
 @Test void occupiedWindowsErrorFileCannotReplaceSuccessfulModelResult() throws Exception {
  org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows"));
  Path run=Files.createDirectory(directory.resolve("run")),schema=run.resolve("schema.json"),output=run.resolve("answer.json"),errors=run.resolve("stderr-private.txt");
  Files.writeString(schema,"{}");Files.writeString(output,"{}");Files.writeString(errors,"private fixture");
  try(var held=java.nio.channels.FileChannel.open(errors,StandardOpenOption.READ,com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
   assertThrows(java.nio.file.FileSystemException.class,()->Files.delete(errors));
   assertDoesNotThrow(()->InternshipModel.cleanupRun(run,schema,output,errors));
   assertFalse(Files.exists(schema));assertFalse(Files.exists(output));assertTrue(Files.exists(errors));
  }
  InternshipModel.cleanupRun(run,errors);assertFalse(Files.exists(run));
 }
}
