package com.platform.cicd.jenkins;

import com.platform.cicd.pipeline.JenkinsCommandStrategy;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.ProjectDetectionService;

public final class JenkinsPipelineXmlGenerator {

    public static final String CORRELATION_PARAM_NAME = "PLATFORM_BUILD_ID";

    private JenkinsPipelineXmlGenerator() {
        // Utility class
    }

    /**
     * Generates a standard Jenkins Pipeline (workflow-job) XML configuration pointing to Git SCM.
     * Prevents XML injection and ensures credentials are never embedded in the configuration.
     * Configures the PLATFORM_BUILD_ID parameter definition so generated jobs accept and preserve correlation identifiers.
     *
     * @param gitUrl Repository Git clone URL (must not contain embedded credentials)
     * @param branch Target branch to build
     * @param scriptPath Path to the pipeline Jenkinsfile (e.g. "Jenkinsfile")
     * @param description Job description
     * @return Well-formed Jenkins Pipeline XML configuration string
     */
    public static String generateScmPipelineXml(String gitUrl, String branch, String scriptPath, String description) {
        validateInputs(gitUrl, branch, scriptPath);

        String safeGitUrl = escapeXml(gitUrl.trim());
        String safeBranch = escapeXml(formatBranchSpec(branch.trim()));
        String safeScriptPath = escapeXml(scriptPath != null && !scriptPath.isBlank() ? scriptPath.trim() : "Jenkinsfile");
        String safeDescription = escapeXml(description != null ? description.trim() : "Platform managed CI/CD pipeline");

        return String.format("""
                <?xml version='1.1' encoding='UTF-8'?>
                <flow-definition plugin="workflow-job">
                  <actions/>
                  <description>%s</description>
                  <keepDependencies>false</keepDependencies>
                  <properties>
                    <org.jenkinsci.plugins.workflow.job.properties.DisableConcurrentBuildsJobProperty>
                      <abortPrevious>false</abortPrevious>
                    </org.jenkinsci.plugins.workflow.job.properties.DisableConcurrentBuildsJobProperty>
                    <hudson.model.ParametersDefinitionProperty>
                      <parameterDefinitions>
                        <hudson.model.StringParameterDefinition>
                          <name>%s</name>
                          <description>Platform build correlation identifier</description>
                          <defaultValue></defaultValue>
                          <trim>true</trim>
                        </hudson.model.StringParameterDefinition>
                      </parameterDefinitions>
                    </hudson.model.ParametersDefinitionProperty>
                  </properties>
                  <definition class="org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition" plugin="workflow-cps">
                    <scm class="hudson.plugins.git.GitSCM" plugin="git">
                      <configVersion>2</configVersion>
                      <userRemoteConfigs>
                        <hudson.plugins.git.UserRemoteConfig>
                          <url>%s</url>
                        </hudson.plugins.git.UserRemoteConfig>
                      </userRemoteConfigs>
                      <branches>
                        <hudson.plugins.git.BranchSpec>
                          <name>%s</name>
                        </hudson.plugins.git.BranchSpec>
                      </branches>
                      <doGenerateSubmoduleConfigurations>false</doGenerateSubmoduleConfigurations>
                      <submoduleCfg class="empty-list"/>
                      <extensions/>
                    </scm>
                    <scriptPath>%s</scriptPath>
                    <lightweight>true</lightweight>
                  </definition>
                  <triggers/>
                  <disabled>false</disabled>
                </flow-definition>
                """.trim(),
                safeDescription,
                CORRELATION_PARAM_NAME,
                safeGitUrl,
                safeBranch,
                safeScriptPath
        );
    }

    /**
     * Convenience method to generate standard SCM pipeline XML with default Jenkinsfile path.
     */
    public static String generatePipelineXml(String gitUrl, String branch) {
        return generateScmPipelineXml(gitUrl, branch, "Jenkinsfile", "Automated CI/CD Platform Pipeline");
    }

    /**
     * Generates a declarative Jenkins Pipeline (CpsFlowDefinition) XML configuration
     * tailored to the pipeline's detected technology, validated install/build/test commands,
     * and Docker BuildKit configuration. Credentials are never embedded in the XML.
     */
    public static String generateConfiguredPipelineXml(Pipeline pipeline, String gitUrl) {
        return generateConfiguredPipelineXml(pipeline, gitUrl, JenkinsExecutionEnvironment.LINUX, JenkinsCommandStrategy.WindowsShell.BAT);
    }

    public static String generateConfiguredPipelineXml(Pipeline pipeline,
                                                       String gitUrl,
                                                       JenkinsExecutionEnvironment executionEnvironment,
                                                       JenkinsCommandStrategy.WindowsShell windowsShell) {
        if (pipeline == null) {
            throw new IllegalArgumentException("Pipeline cannot be null");
        }
        String branch = (pipeline.getBranch() != null && !pipeline.getBranch().isBlank())
                ? pipeline.getBranch().trim()
                : "main";
        validateInputs(gitUrl, branch, pipeline.getDockerfilePath());

        // 1. If a repository Jenkinsfile was detected and selected, execute that exact Jenkinsfile path via SCM
        if ("DETECTED".equalsIgnoreCase(pipeline.getJenkinsfileSource())
                && pipeline.getJenkinsfilePath() != null
                && !pipeline.getJenkinsfilePath().isBlank()) {
            return generateScmPipelineXml(
                    gitUrl,
                    branch,
                    pipeline.getJenkinsfilePath().trim(),
                    "Platform managed pipeline: " + pipeline.getName()
            );
        }

        // 2. If an AI-generated or user-edited Jenkinsfile script was approved, embed that exact script
        //    with explicit git checkout (inline CpsFlowDefinition does not have an SCM context for 'checkout scm')
        if (pipeline.getJenkinsfileContent() != null && !pipeline.getJenkinsfileContent().isBlank()) {
            boolean isPrivate = pipeline.getRepository() != null && Boolean.TRUE.equals(pipeline.getRepository().getIsPrivate());
            String normalizedScript = normalizeInlinePipelineScript(pipeline.getJenkinsfileContent(), branch, gitUrl, isPrivate);
            String safeDescription = escapeXml("Platform managed pipeline: " + pipeline.getName());
            return String.format("""
                    <?xml version='1.1' encoding='UTF-8'?>
                    <flow-definition plugin="workflow-job">
                      <actions/>
                      <description>%s</description>
                      <keepDependencies>false</keepDependencies>
                      <properties>
                        <hudson.model.ParametersDefinitionProperty>
                          <parameterDefinitions>
                            <hudson.model.StringParameterDefinition>
                              <name>%s</name>
                              <description>Platform build correlation identifier</description>
                              <defaultValue></defaultValue>
                              <trim>true</trim>
                            </hudson.model.StringParameterDefinition>
                          </parameterDefinitions>
                        </hudson.model.ParametersDefinitionProperty>
                      </properties>
                      <definition class="org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition" plugin="workflow-cps">
                        <script>%s</script>
                        <sandbox>true</sandbox>
                      </definition>
                      <triggers/>
                      <disabled>false</disabled>
                    </flow-definition>
                    """.trim(),
                    safeDescription,
                    CORRELATION_PARAM_NAME,
                    escapeXml(normalizedScript)
            );
        }

        if (executionEnvironment == null || executionEnvironment == JenkinsExecutionEnvironment.UNKNOWN) {
            throw new IllegalStateException(
                    "Cannot generate Jenkins pipeline script: Jenkins agent execution environment is UNKNOWN. "
                            + "Ensure Jenkins is reachable or configure an explicit Jenkinsfile for the target agent OS."
            );
        }

        ProjectDetectionService.validateCommand("Install command", pipeline.getInstallCommand());
        ProjectDetectionService.validateCommand("Build command", pipeline.getBuildCommand());
        ProjectDetectionService.validateCommand("Test command", pipeline.getTestCommand());
        ProjectDetectionService.validateDockerfilePath(pipeline.getDockerfilePath());
        ProjectDetectionService.validateDockerImage(pipeline.getDockerImageName(), pipeline.getDockerImageTag());

        boolean isPrivate = pipeline.getRepository() != null && Boolean.TRUE.equals(pipeline.getRepository().getIsPrivate());
        String checkoutStep = buildExplicitGitCheckoutStep(branch, gitUrl, isPrivate, "github-credentials");
        StringBuilder stages = new StringBuilder();
        stages.append(String.format("""
                    stage('Source Checkout') {
                      steps {
                        %s
                      }
                    }
                """, checkoutStep));

        if (pipeline.getInstallCommand() != null && !pipeline.getInstallCommand().isBlank()) {
            String step = JenkinsCommandStrategy.toJenkinsStep(
                    pipeline.getInstallCommand().trim(), executionEnvironment, windowsShell, java.util.Collections.emptyList());
            stages.append(String.format("""
                        stage('Dependency Installation') {
                          steps {
                            %s
                          }
                        }
                    """, step));
        }

        if (pipeline.getBuildCommand() != null && !pipeline.getBuildCommand().isBlank()) {
            String step = JenkinsCommandStrategy.toJenkinsStep(
                    pipeline.getBuildCommand().trim(), executionEnvironment, windowsShell, java.util.Collections.emptyList());
            stages.append(String.format("""
                        stage('Build') {
                          steps {
                            %s
                          }
                        }
                    """, step));
        }

        if (pipeline.getTestCommand() != null && !pipeline.getTestCommand().isBlank()) {
            String step = JenkinsCommandStrategy.toJenkinsStep(
                    pipeline.getTestCommand().trim(), executionEnvironment, windowsShell, java.util.Collections.emptyList());
            stages.append(String.format("""
                        stage('Automated Testing') {
                          steps {
                            %s
                          }
                        }
                    """, step));
        }

        if (pipeline.getDockerImageName() != null && !pipeline.getDockerImageName().isBlank()) {
            String dockerfile = (pipeline.getDockerfilePath() != null && !pipeline.getDockerfilePath().isBlank())
                    ? pipeline.getDockerfilePath().trim()
                    : "Dockerfile";
            String tag = (pipeline.getDockerImageTag() != null && !pipeline.getDockerImageTag().isBlank())
                    ? pipeline.getDockerImageTag().trim()
                    : "latest";
            String imageRef = pipeline.getDockerImageName().trim() + ":" + tag;

            String dockerBuildStep = JenkinsCommandStrategy.toJenkinsStep(
                    "docker build -f " + dockerfile + " -t " + imageRef + " .",
                    executionEnvironment, windowsShell, java.util.Collections.emptyList());
            String dockerInspectStep = JenkinsCommandStrategy.toJenkinsStep(
                    "docker image inspect " + imageRef,
                    executionEnvironment, windowsShell, java.util.Collections.emptyList());

            stages.append(String.format("""
                        stage('Docker Image Build') {
                          steps {
                            %s
                          }
                        }
                        stage('Image Validation') {
                          steps {
                            %s
                          }
                        }
                    """, dockerBuildStep, dockerInspectStep));
        }

        String pipelineScript = String.format("""
                pipeline {
                  agent any
                  stages {
                %s  }
                }
                """, stages);

        String safeDescription = escapeXml("Platform managed pipeline: " + pipeline.getName());
        return String.format("""
                <?xml version='1.1' encoding='UTF-8'?>
                <flow-definition plugin="workflow-job">
                  <actions/>
                  <description>%s</description>
                  <keepDependencies>false</keepDependencies>
                  <properties>
                    <hudson.model.ParametersDefinitionProperty>
                      <parameterDefinitions>
                        <hudson.model.StringParameterDefinition>
                          <name>%s</name>
                          <description>Platform build correlation identifier</description>
                          <defaultValue></defaultValue>
                          <trim>true</trim>
                        </hudson.model.StringParameterDefinition>
                      </parameterDefinitions>
                    </hudson.model.ParametersDefinitionProperty>
                  </properties>
                  <definition class="org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition" plugin="workflow-cps">
                    <script>%s</script>
                    <sandbox>true</sandbox>
                  </definition>
                  <triggers/>
                  <disabled>false</disabled>
                </flow-definition>
                """.trim(),
                safeDescription,
                CORRELATION_PARAM_NAME,
                escapeXml(pipelineScript)
        );
    }

    private static String escapeGroovy(String input) {
        if (input == null) return "";
        return input.replace("\\", "\\\\").replace("'", "\\'");
    }

    public static String buildExplicitGitCheckoutStep(String branch, String gitUrl, boolean isPrivate, String credentialsId) {
        String safeBranch = escapeGroovy(branch != null && !branch.isBlank() ? branch.trim() : "main");
        String safeUrl = escapeGroovy(gitUrl.trim());
        if (isPrivate) {
            String safeCreds = escapeGroovy(credentialsId != null && !credentialsId.isBlank() ? credentialsId.trim() : "github-credentials");
            return String.format("git branch: '%s', credentialsId: '%s', url: '%s'", safeBranch, safeCreds, safeUrl);
        }
        return String.format("git branch: '%s', url: '%s'", safeBranch, safeUrl);
    }

    public static String normalizeInlinePipelineScript(String script, String branch, String gitUrl, boolean isPrivate) {
        if (script == null) {
            return "";
        }
        String explicitCheckout = buildExplicitGitCheckoutStep(branch, gitUrl, isPrivate, "github-credentials");
        return script.replaceAll("(?m)\\bcheckout\\s+scm\\b", explicitCheckout);
    }

    private static void validateInputs(String gitUrl, String branch, String scriptPath) {
        if (gitUrl == null || gitUrl.isBlank()) {
            throw new IllegalArgumentException("Git URL cannot be null or blank");
        }
        if (gitUrl.contains("@")) {
            throw new IllegalArgumentException("Git URL must not contain embedded authentication credentials or tokens");
        }
        if (!gitUrl.startsWith("https://") && !gitUrl.startsWith("http://") && !gitUrl.startsWith("git://") && !gitUrl.startsWith("ssh://")) {
            throw new IllegalArgumentException("Git URL must use a supported protocol (https://, http://, git://, ssh://)");
        }

        if (branch == null || branch.isBlank()) {
            throw new IllegalArgumentException("Branch cannot be null or blank");
        }
        if (branch.contains("..") || branch.contains("\\") || !branch.matches("^[a-zA-Z0-9_./*-]+$")) {
            throw new IllegalArgumentException("Branch name contains invalid characters");
        }

        if (scriptPath != null && scriptPath.contains("..")) {
            throw new IllegalArgumentException("Script path must not contain path traversal characters ('..')");
        }
    }

    public static String formatBranchSpec(String branch) {
        String clean = branch.startsWith("refs/heads/") ? branch.substring("refs/heads/".length()) : branch;
        return clean.startsWith("*/") ? clean : "*/" + clean;
    }

    public static String escapeXml(String input) {
        if (input == null) {
            return "";
        }
        return input.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}

