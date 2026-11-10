package com.platform.cicd.jenkins;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JenkinsPipelineXmlGeneratorTest {

    @Test
    @DisplayName("Should generate valid SCM pipeline XML with sanitized branch and XML escaping")
    void generateScmPipelineXml_Valid() {
        String xml = JenkinsPipelineXmlGenerator.generateScmPipelineXml(
                "https://github.com/my-org/my-repo.git",
                "feature/my-feature",
                "Jenkinsfile",
                "Pipeline for <Test> & 'Production'"
        );

        assertTrue(xml.startsWith("<?xml version='1.1' encoding='UTF-8'?>"));
        assertTrue(xml.contains("<url>https://github.com/my-org/my-repo.git</url>"));
        assertTrue(xml.contains("<name>*/feature/my-feature</name>"));
        assertTrue(xml.contains("<scriptPath>Jenkinsfile</scriptPath>"));
        assertTrue(xml.contains("Pipeline for &lt;Test&gt; &amp; &apos;Production&apos;"));
        assertTrue(xml.contains("<name>PLATFORM_BUILD_ID</name>"));
        assertTrue(xml.contains("Platform build correlation identifier"));
        assertFalse(xml.contains("<Test>"));
    }

    @Test
    @DisplayName("Should normalize branch prefix when already provided with */ or refs/heads/")
    void generateScmPipelineXml_PreserveBranchPrefix() {
        String xml1 = JenkinsPipelineXmlGenerator.generatePipelineXml("https://github.com/org/repo.git", "*/release-1.0");
        assertTrue(xml1.contains("<name>*/release-1.0</name>"));

        String xml2 = JenkinsPipelineXmlGenerator.generatePipelineXml("https://github.com/org/repo.git", "refs/heads/main");
        assertTrue(xml2.contains("<name>*/main</name>"));
    }

    @Test
    @DisplayName("Should reject URLs containing embedded credentials or user tokens")
    void generatePipelineXml_RejectEmbeddedCredentials() {
        assertThrows(IllegalArgumentException.class, () ->
                JenkinsPipelineXmlGenerator.generatePipelineXml("https://user:password@github.com/org/repo.git", "main"));

        assertThrows(IllegalArgumentException.class, () ->
                JenkinsPipelineXmlGenerator.generatePipelineXml("https://ghp_secretToken@github.com/org/repo.git", "main"));
    }

    @Test
    @DisplayName("Should reject invalid or unsupported protocols")
    void generatePipelineXml_RejectInvalidProtocols() {
        assertThrows(IllegalArgumentException.class, () ->
                JenkinsPipelineXmlGenerator.generatePipelineXml("ftp://github.com/org/repo.git", "main"));

        assertThrows(IllegalArgumentException.class, () ->
                JenkinsPipelineXmlGenerator.generatePipelineXml("file:///etc/passwd", "main"));

        assertThrows(IllegalArgumentException.class, () ->
                JenkinsPipelineXmlGenerator.generatePipelineXml("javascript:alert(1)", "main"));
    }

    @Test
    @DisplayName("Should reject path traversal in scriptPath")
    void generateScmPipelineXml_RejectPathTraversalInScriptPath() {
        assertThrows(IllegalArgumentException.class, () ->
                JenkinsPipelineXmlGenerator.generateScmPipelineXml(
                        "https://github.com/org/repo.git",
                        "main",
                        "../../etc/Jenkinsfile",
                        "Traversing path"
                ));
    }

    @Test
    @DisplayName("Should reject invalid branch specifications")
    void generatePipelineXml_RejectInvalidBranch() {
        assertThrows(IllegalArgumentException.class, () ->
                JenkinsPipelineXmlGenerator.generatePipelineXml("https://github.com/org/repo.git", ""));

        assertThrows(IllegalArgumentException.class, () ->
                JenkinsPipelineXmlGenerator.generatePipelineXml("https://github.com/org/repo.git", "../evil-branch"));

        assertThrows(IllegalArgumentException.class, () ->
                JenkinsPipelineXmlGenerator.generatePipelineXml("https://github.com/org/repo.git", "main; rm -rf /"));
    }

    @Test
    @DisplayName("Should escape XML special characters properly")
    void escapeXml_ProperlyEscapesCharacters() {
        assertEquals("&lt;script&gt;&amp;&quot;&apos;&lt;/script&gt;",
                JenkinsPipelineXmlGenerator.escapeXml("<script>&\"'</script>"));
    }
}

