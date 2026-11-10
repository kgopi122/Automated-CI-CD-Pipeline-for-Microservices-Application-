package com.platform.cicd.jenkins;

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

