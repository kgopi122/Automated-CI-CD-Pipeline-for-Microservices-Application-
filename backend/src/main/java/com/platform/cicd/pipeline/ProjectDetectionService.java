package com.platform.cicd.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Inspects repository tree paths and manifest contents (pom.xml, build.gradle,
 * package.json, vite.config.*, next.config.*, requirements.txt, pyproject.toml,
 * go.mod, Cargo.toml, Dockerfile, docker-compose.*, Jenkinsfile, GitHub workflows)
 * to identify technology stacks and suggest validated build/test/install commands.
 */
@Service
public class ProjectDetectionService {

    private static final Pattern SHELL_INJECTION_PATTERN = Pattern.compile("[;&|`$><\\r\\n]");
    private static final Pattern DOCKER_IMAGE_NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._/-]{0,127}$");
    private static final Pattern DOCKER_TAG_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,100}$");
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final Set<String> MANIFEST_FILENAMES = Set.of(
            "pom.xml",
            "build.gradle",
            "build.gradle.kts",
            "settings.gradle",
            "settings.gradle.kts",
            "package.json",
            "vite.config.js",
            "vite.config.ts",
            "vite.config.mjs",
            "next.config.js",
            "next.config.mjs",
            "next.config.ts",
            "requirements.txt",
            "pyproject.toml",
            "Pipfile",
            "go.mod",
            "Cargo.toml",
            "mvnw",
            "mvnw.cmd",
            "gradlew",
            "gradlew.bat",
            "Dockerfile",
            "compose.yaml",
            "compose.yml",
            "docker-compose.yml",
            "docker-compose.yaml",
            "Jenkinsfile",
            "Jenkinsfile.groovy"
    );

    public ProjectDetectionResponse detect(List<String> rootFiles,
                                           String pomXmlContent,
                                           String packageJsonContent,
                                           String repoFullName,
                                           String defaultBranch) {
        Map<String, String> manifests = new LinkedHashMap<>();
        if (pomXmlContent != null) manifests.put("pom.xml", pomXmlContent);
        if (packageJsonContent != null) manifests.put("package.json", packageJsonContent);
        return detect(rootFiles, manifests, repoFullName, defaultBranch);
    }

    public ProjectDetectionResponse detect(List<String> repoPaths,
                                           Map<String, String> manifestContents,
                                           String repoFullName,
                                           String defaultBranch) {
        List<String> safePaths = repoPaths != null ? repoPaths : Collections.emptyList();
        Map<String, String> safeManifests = manifestContents != null ? manifestContents : Collections.emptyMap();

        List<String> detectedFiles = new ArrayList<>();
        List<String> pomCandidates = new ArrayList<>();
        List<String> gradleCandidates = new ArrayList<>();
        List<String> pkgCandidates = new ArrayList<>();
        List<String> reqCandidates = new ArrayList<>();
        List<String> pyprojectCandidates = new ArrayList<>();
        List<String> pipfileCandidates = new ArrayList<>();
        List<String> goModCandidates = new ArrayList<>();
        List<String> cargoCandidates = new ArrayList<>();
        List<String> dotnetCandidates = new ArrayList<>();
        String dockerfilePath = null;
        boolean hasViteConfig = false;
        boolean hasNextConfig = false;
        boolean hasCompose = false;
        boolean hasExistingCi = false;
        boolean hasPythonTests = false;
        boolean hasGoTests = false;

        for (String rawPath : safePaths) {
            if (rawPath == null || rawPath.isBlank()) continue;
            String fileName = baseName(rawPath);

            if (MANIFEST_FILENAMES.contains(fileName)
                    || fileName.endsWith(".sln") || fileName.endsWith(".csproj")
                    || fileName.startsWith("Dockerfile.") || fileName.endsWith(".Dockerfile")
                    || fileName.startsWith("Jenkinsfile.")
                    || isCiWorkflowPath(rawPath)) {
                detectedFiles.add(rawPath);
            }
            if ("pom.xml".equals(fileName)) pomCandidates.add(rawPath);
            if ("build.gradle".equals(fileName) || "build.gradle.kts".equals(fileName)) gradleCandidates.add(rawPath);
            if ("package.json".equals(fileName)) pkgCandidates.add(rawPath);
            if ("requirements.txt".equals(fileName)) reqCandidates.add(rawPath);
            if ("pyproject.toml".equals(fileName)) pyprojectCandidates.add(rawPath);
            if ("Pipfile".equals(fileName)) pipfileCandidates.add(rawPath);
            if ("go.mod".equals(fileName)) goModCandidates.add(rawPath);
            if ("Cargo.toml".equals(fileName)) cargoCandidates.add(rawPath);
            if (fileName.endsWith(".sln") || fileName.endsWith(".csproj")) dotnetCandidates.add(rawPath);
            if (("Dockerfile".equals(fileName) || fileName.startsWith("Dockerfile.") || fileName.endsWith(".Dockerfile"))
                    && (dockerfilePath == null || !rawPath.contains("/"))) {
                dockerfilePath = rawPath;
            }
            if (fileName.startsWith("vite.config.")) hasViteConfig = true;
            if (fileName.startsWith("next.config.")) hasNextConfig = true;
            if ("docker-compose.yml".equals(fileName) || "docker-compose.yaml".equals(fileName)
                    || "compose.yml".equals(fileName) || "compose.yaml".equals(fileName)) hasCompose = true;
            if ("Jenkinsfile".equals(fileName) || "Jenkinsfile.groovy".equals(fileName)
                    || fileName.startsWith("Jenkinsfile.") || isCiWorkflowPath(rawPath)) hasExistingCi = true;
            if (fileName.endsWith("_test.py") || (fileName.startsWith("test_") && fileName.endsWith(".py"))) hasPythonTests = true;
            if (fileName.endsWith("_test.go")) hasGoTests = true;
        }

        String pomPath = selectPrimaryBuildFile(pomCandidates, safeManifests, true);
        String gradlePath = selectPrimaryBuildFile(gradleCandidates, safeManifests, false);
        String pkgPath = selectPrimaryBuildFile(pkgCandidates, safeManifests, false);
        String reqTxtPath = selectPrimaryBuildFile(reqCandidates, safeManifests, false);
        String pyprojectPath = selectPrimaryBuildFile(pyprojectCandidates, safeManifests, false);
        String pipfilePath = selectPrimaryBuildFile(pipfileCandidates, safeManifests, false);
        String goModPath = selectPrimaryBuildFile(goModCandidates, safeManifests, false);
        String cargoPath = selectPrimaryBuildFile(cargoCandidates, safeManifests, false);
        String dotnetPath = selectPrimaryBuildFile(dotnetCandidates, safeManifests, false);

        String pomContent = findContent(safeManifests, pomPath, "pom.xml");
        String pkgContent = findContent(safeManifests, pkgPath, "package.json");
        String reqContent = findContent(safeManifests, reqTxtPath, "requirements.txt");
        String pyprojectContent = findContent(safeManifests, pyprojectPath, "pyproject.toml");

        Set<String> stacks = new LinkedHashSet<>();
        if (pomPath != null) {
            boolean isSpring = pomContent != null && pomContent.contains("spring-boot");
            stacks.add(isSpring ? "JAVA_SPRING_MAVEN" : "JAVA_MAVEN");
        }
        if (gradlePath != null) stacks.add("JAVA_GRADLE");
        if (pkgPath != null) stacks.add(classifyNodeTechnology(pkgContent, hasViteConfig, hasNextConfig));
        if (reqTxtPath != null || pyprojectPath != null || pipfilePath != null) stacks.add("PYTHON");
        if (goModPath != null) stacks.add("GO");
        if (cargoPath != null) stacks.add("RUST");
        if (dotnetPath != null) stacks.add("DOTNET");
        if (stacks.isEmpty() && (dockerfilePath != null || hasCompose)) stacks.add("DOCKER");

        String technology = stacks.isEmpty() ? "GENERIC" : stacks.iterator().next();
        String label = formatTechnologyLabel(technology);

        Map<String, String> sources = new LinkedHashMap<>();
        String installCmd = "";
        String buildCmd = "";
        String testCmd = "";
        String buildSystem = "None";
        String buildFilePath = null;
        boolean wrapperDetected = false;

        switch (technology) {
            case "JAVA_SPRING_MAVEN", "JAVA_MAVEN" -> {
                buildSystem = "Maven";
                buildFilePath = pomPath;
                wrapperDetected = hasWrapperInDirOrRoot(safePaths, dirOf(pomPath), "mvnw", "mvnw.cmd");
                sources.put("technology", pomPath);
                installCmd = "mvn dependency:resolve";
                buildCmd = "mvn clean package -DskipTests";
                testCmd = "mvn test";
                sources.put("install", pomPath);
                sources.put("build", pomPath);
                sources.put("test", pomPath);
            }
            case "JAVA_GRADLE" -> {
                buildSystem = "Gradle";
                buildFilePath = gradlePath;
                wrapperDetected = hasWrapperInDirOrRoot(safePaths, dirOf(gradlePath), "gradlew", "gradlew.bat");
                sources.put("technology", gradlePath);
                installCmd = "./gradlew dependencies";
                buildCmd = "./gradlew build -x test";
                testCmd = "./gradlew test";
                sources.put("install", gradlePath);
                sources.put("build", gradlePath);
                sources.put("test", gradlePath);
            }
            case "NODE_NEXT", "NODE_REACT", "NODE_JS" -> {
                buildSystem = "Node.js (npm)";
                buildFilePath = pkgPath;
                sources.put("technology", pkgPath);
                installCmd = "npm ci";
                sources.put("install", pkgPath);
                Map<String, String> scripts = parsePackageJsonScripts(pkgContent);
                if (scripts.containsKey("build")) {
                    buildCmd = "npm run build";
                    sources.put("build", pkgPath + " (scripts.build)");
                } else {
                    sources.put("build", "No build script in " + pkgPath);
                }
                if (scripts.containsKey("test") && !isPlaceholderNpmTest(scripts.get("test"))) {
                    testCmd = "npm test -- --watchAll=false";
                    sources.put("test", pkgPath + " (scripts.test)");
                } else {
                    sources.put("test", "No test script detected in " + pkgPath);
                }
            }
            case "PYTHON" -> {
                buildSystem = pipfilePath != null ? "Python (Pipenv)" : "Python (pip)";
                String pyManifest = reqTxtPath != null ? reqTxtPath : (pyprojectPath != null ? pyprojectPath : pipfilePath);
                buildFilePath = pyManifest;
                sources.put("technology", pyManifest);
                if (reqTxtPath != null) {
                    installCmd = "pip install -r " + baseName(reqTxtPath);
                } else if (pipfilePath != null) {
                    installCmd = "pipenv install --dev";
                } else {
                    installCmd = "pip install -e .";
                }
                sources.put("install", pyManifest);
                if (pyprojectContent != null && pyprojectContent.contains("[build-system]")) {
                    buildCmd = "python -m build";
                    sources.put("build", pyprojectPath);
                } else {
                    buildCmd = "python -m compileall .";
                    sources.put("build", pyManifest);
                }
                boolean hasPytest = hasPythonTests
                        || (reqContent != null && reqContent.toLowerCase(Locale.ROOT).contains("pytest"))
                        || (pyprojectContent != null && pyprojectContent.toLowerCase(Locale.ROOT).contains("pytest"));
                if (hasPytest) {
                    testCmd = "pytest";
                    sources.put("test", hasPythonTests ? "Python test files" : pyManifest);
                } else {
                    sources.put("test", "No test framework detected");
                }
            }
            case "GO" -> {
                buildSystem = "Go Modules";
                buildFilePath = goModPath;
                sources.put("technology", goModPath);
                installCmd = "go mod download";
                buildCmd = "go build ./...";
                sources.put("install", goModPath);
                sources.put("build", goModPath);
                if (hasGoTests) {
                    testCmd = "go test ./...";
                    sources.put("test", "Go *_test.go files");
                } else {
                    sources.put("test", "No *_test.go files detected");
                }
            }
            case "RUST" -> {
                buildSystem = "Cargo (Rust)";
                buildFilePath = cargoPath;
                sources.put("technology", cargoPath);
                installCmd = "cargo fetch";
                buildCmd = "cargo build --release";
                testCmd = "cargo test";
                sources.put("install", cargoPath);
                sources.put("build", cargoPath);
                sources.put("test", cargoPath);
            }
            case "DOTNET" -> {
                buildSystem = ".NET SDK";
                buildFilePath = dotnetPath;
                sources.put("technology", dotnetPath);
                installCmd = "dotnet restore";
                buildCmd = "dotnet build --configuration Release --no-restore";
                testCmd = "dotnet test --no-build";
                sources.put("install", dotnetPath);
                sources.put("build", dotnetPath);
                sources.put("test", dotnetPath);
            }
            case "DOCKER" -> {
                buildSystem = "Docker";
                buildFilePath = dockerfilePath;
                sources.put("technology", dockerfilePath != null ? dockerfilePath : "docker-compose");
                sources.put("test", "No test command detected");
            }
            default -> {
                buildSystem = "None";
                sources.put("technology", "No standard manifest detected");
                sources.put("test", "No test command detected");
            }
        }

        boolean hasDockerfile = dockerfilePath != null;
        String dockerBuildContext = ".";
        if (hasDockerfile && dockerfilePath.contains("/")) {
            dockerBuildContext = dockerfilePath.substring(0, dockerfilePath.lastIndexOf('/'));
        }
        if (hasDockerfile) {
            sources.put("docker", dockerfilePath);
        } else {
            sources.put("docker", "No Dockerfile detected");
        }

        List<ServiceAnalysisDto> services = analyzeServices(safePaths, safeManifests);
        if (services.size() > 1 && !"GENERIC".equals(technology)) {
            label = "Microservices — " + label;
        }

        boolean isMonorepoOrMultiTech = stacks.size() > 1 || services.size() > 1 || (detectedFiles.stream().anyMatch(p -> p.contains("/")));
        String confidence = "GENERIC".equals(technology) ? "LOW" : (isMonorepoOrMultiTech ? "MEDIUM" : "HIGH");
        String ambiguityReason = null;
        if (stacks.size() > 1) {
            ambiguityReason = "Multiple technology stacks detected (" + String.join(", ", stacks) + "). Confirm the primary stack.";
        } else if (services.size() > 1 || (detectedFiles.stream().anyMatch(p -> p.contains("/")) && !stacks.isEmpty())) {
            ambiguityReason = "Multiple microservice directories detected (" + services.size() + " services). Select a target service or confirm commands.";
        }

        String projectRootDirectory = buildFilePath != null ? dirOf(buildFilePath) : ".";
        boolean isMultiModuleMaven = pomContent != null && pomContent.contains("<modules>");
        String projectStructure;
        if (buildFilePath == null) {
            projectStructure = "NONE";
        } else if (isMultiModuleMaven) {
            projectStructure = "MULTI_MODULE";
        } else if (services.size() > 1) {
            projectStructure = "MONOREPO";
        } else {
            projectStructure = "SINGLE_MODULE";
        }

        List<String> searchedBuildFiles = List.of(
                "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
                "package.json", "requirements.txt", "pyproject.toml", "Pipfile",
                "go.mod", "Cargo.toml", "*.sln", "*.csproj", "Dockerfile"
        );

        String selectionReason;
        if (buildFilePath == null) {
            selectionReason = "No supported build configuration found. Searched for: "
                    + String.join(", ", searchedBuildFiles)
                    + ". Add a supported build manifest or configure commands manually.";
        } else if (isMultiModuleMaven) {
            selectionReason = "Selected multi-module parent POM at '" + buildFilePath + "' (contains <modules>).";
        } else if (!".".equals(projectRootDirectory)) {
            selectionReason = "Selected nested build file '" + buildFilePath + "' (project root: '" + projectRootDirectory + "').";
        } else {
            selectionReason = "Selected root-level build file '" + buildFilePath + "'.";
        }

        return ProjectDetectionResponse.builder()
                .detectedTechnology(technology)
                .technologyLabel(label)
                .detectedTechnologies(new ArrayList<>(stacks))
                .detectedFiles(detectedFiles)
                .confidence(confidence)
                .ambiguous(ambiguityReason != null)
                .ambiguityReason(ambiguityReason)
                .hasExistingCiConfig(hasExistingCi)
                .suggestedInstallCommand(installCmd)
                .suggestedBuildCommand(buildCmd)
                .suggestedTestCommand(testCmd)
                .commandSources(sources)
                .hasDockerfile(hasDockerfile)
                .buildSystem(buildSystem)
                .buildFilePath(buildFilePath)
                .projectRootDirectory(projectRootDirectory)
                .projectStructure(projectStructure)
                .wrapperDetected(wrapperDetected)
                .selectionReason(selectionReason)
                .searchedBuildFiles(searchedBuildFiles)
                .hasDockerCompose(hasCompose)
                .suggestedDockerfilePath(hasDockerfile ? dockerfilePath : "")
                .suggestedDockerBuildContext(hasDockerfile ? dockerBuildContext : ".")
                .suggestedDockerImageName(sanitizeDockerImageName(repoFullName))
                .suggestedDockerImageTag("latest")
                .defaultBranch(defaultBranch != null && !defaultBranch.isBlank() ? defaultBranch : "main")
                .services(services)
                .build();
    }

    private List<ServiceAnalysisDto> analyzeServices(List<String> paths, Map<String, String> manifests) {
        Map<String, List<String>> byDir = new LinkedHashMap<>();
        for (String p : paths) {
            if (p == null || p.isBlank()) continue;
            String base = baseName(p);
            boolean isServiceFile = "pom.xml".equals(base)
                    || "build.gradle".equals(base) || "build.gradle.kts".equals(base)
                    || "package.json".equals(base)
                    || "requirements.txt".equals(base) || "pyproject.toml".equals(base)
                    || "go.mod".equals(base) || "Cargo.toml".equals(base)
                    || "Dockerfile".equals(base) || base.startsWith("Dockerfile.") || base.endsWith(".Dockerfile");
            if (!isServiceFile) continue;
            String dir = p.contains("/") ? p.substring(0, p.lastIndexOf('/')) : ".";
            byDir.computeIfAbsent(dir, k -> new ArrayList<>()).add(p);
        }

        List<ServiceAnalysisDto> result = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : byDir.entrySet()) {
            String dir = entry.getKey();
            List<String> dirFiles = entry.getValue();
            // Skip root directory if it only has no manifest and there are subdirectories
            String pom = dirFiles.stream().filter(f -> baseName(f).equals("pom.xml")).findFirst().orElse(null);
            String gradle = dirFiles.stream().filter(f -> baseName(f).equals("build.gradle") || baseName(f).equals("build.gradle.kts")).findFirst().orElse(null);
            String pkg = dirFiles.stream().filter(f -> baseName(f).equals("package.json")).findFirst().orElse(null);
            String req = dirFiles.stream().filter(f -> baseName(f).equals("requirements.txt") || baseName(f).equals("pyproject.toml")).findFirst().orElse(null);
            String goMod = dirFiles.stream().filter(f -> baseName(f).equals("go.mod")).findFirst().orElse(null);
            String cargo = dirFiles.stream().filter(f -> baseName(f).equals("Cargo.toml")).findFirst().orElse(null);
            String df = dirFiles.stream().filter(f -> {
                String b = baseName(f);
                return "Dockerfile".equals(b) || b.startsWith("Dockerfile.") || b.endsWith(".Dockerfile");
            }).findFirst().orElse(null);

            String tech = "GENERIC";
            String framework = "Unknown";
            String depMgr = "None";
            String install = "";
            String build = "";
            String test = "";
            String status = "DETECTED";

            if (pom != null) {
                String c = manifests.getOrDefault(pom, "");
                boolean spring = c.contains("spring-boot");
                tech = spring ? "JAVA_SPRING_MAVEN" : "JAVA_MAVEN";
                framework = spring ? "Spring Boot" : "Java";
                depMgr = "Maven";
                install = "mvn dependency:resolve";
                build = "mvn clean package -DskipTests";
                test = "mvn test";
            } else if (gradle != null) {
                tech = "JAVA_GRADLE";
                framework = "Java / Gradle";
                depMgr = "Gradle";
                install = "./gradlew dependencies";
                build = "./gradlew build -x test";
                test = "./gradlew test";
            } else if (pkg != null) {
                String c = manifests.getOrDefault(pkg, "");
                tech = classifyNodeTechnology(c, false, false);
                framework = "NODE_NEXT".equals(tech) ? "Next.js" : ("NODE_REACT".equals(tech) ? "React / Vite" : "Node.js");
                depMgr = "npm";
                install = "npm ci";
                Map<String, String> scripts = parsePackageJsonScripts(c);
                build = scripts.containsKey("build") ? "npm run build" : "";
                test = (scripts.containsKey("test") && !isPlaceholderNpmTest(scripts.get("test"))) ? "npm test -- --watchAll=false" : "";
            } else if (req != null) {
                tech = "PYTHON";
                framework = "Python";
                depMgr = baseName(req).equals("pyproject.toml") ? "pyproject / pip" : "pip";
                install = baseName(req).equals("requirements.txt") ? "pip install -r " + req : "pip install -e .";
                build = "python -m compileall .";
                test = "pytest";
                status = "INFERRED";
            } else if (goMod != null) {
                tech = "GO";
                framework = "Go";
                depMgr = "Go Modules";
                install = "go mod download";
                build = "go build ./...";
                test = "go test ./...";
            } else if (cargo != null) {
                tech = "RUST";
                framework = "Rust";
                depMgr = "Cargo";
                install = "cargo fetch";
                build = "cargo build --release";
                test = "cargo test";
            } else if (df != null) {
                tech = "DOCKER";
                framework = "Docker";
                depMgr = "Dockerfile";
                status = "INFERRED";
            } else {
                status = "NEEDS_CONFIGURATION";
            }

            String serviceName = ".".equals(dir) ? "root" : (dir.contains("/") ? dir.substring(dir.lastIndexOf('/') + 1) : dir);
            result.add(ServiceAnalysisDto.builder()
                    .serviceName(serviceName)
                    .servicePath(dir)
                    .technology(tech)
                    .technologyLabel(formatTechnologyLabel(tech))
                    .framework(framework)
                    .dependencyManager(depMgr)
                    .installCommand(install)
                    .buildCommand(build)
                    .testCommand(test)
                    .dockerfilePath(df != null ? df : "")
                    .status(status)
                    .build());
        }
        return result;
    }

    private static String classifyNodeTechnology(String pkgContent, boolean hasViteConfig, boolean hasNextConfig) {
        if (hasNextConfig || (pkgContent != null && pkgContent.contains("\"next\""))) {
            return "NODE_NEXT";
        }
        if (hasViteConfig || (pkgContent != null && (pkgContent.contains("\"react\"") || pkgContent.contains("\"vite\"")))) {
            return "NODE_REACT";
        }
        return "NODE_JS";
    }

    private static String formatTechnologyLabel(String technology) {
        return switch (technology) {
            case "JAVA_SPRING_MAVEN" -> "Java / Spring Boot (Maven)";
            case "JAVA_MAVEN" -> "Java (Maven)";
            case "JAVA_GRADLE" -> "Java (Gradle)";
            case "NODE_NEXT" -> "Next.js / Node.js";
            case "NODE_REACT" -> "React / Vite / Node.js";
            case "NODE_JS" -> "Node.js (npm)";
            case "PYTHON" -> "Python";
            case "GO" -> "Go";
            case "RUST" -> "Rust (Cargo)";
            case "DOTNET" -> ".NET (dotnet)";
            case "DOCKER" -> "Docker Container Application";
            default -> "Custom / Generic Project";
        };
    }

    private static String selectPrimaryBuildFile(List<String> candidates,
                                                 Map<String, String> manifests,
                                                 boolean isMaven) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        List<String> nonFixtures = candidates.stream()
                .filter(p -> !isExampleOrFixturePath(p))
                .toList();
        List<String> pool = nonFixtures.isEmpty() ? candidates : nonFixtures;

        for (String p : pool) {
            if (!p.contains("/")) {
                return p;
            }
        }
        if (isMaven) {
            String bestParent = null;
            int bestDepth = Integer.MAX_VALUE;
            for (String p : pool) {
                String content = manifests.get(p);
                if (content != null && content.contains("<modules>")) {
                    int depth = countSlashes(p);
                    if (depth < bestDepth) {
                        bestDepth = depth;
                        bestParent = p;
                    }
                }
            }
            if (bestParent != null) {
                return bestParent;
            }
        }
        String best = pool.get(0);
        int bestDepth = countSlashes(best);
        for (String p : pool) {
            int depth = countSlashes(p);
            if (depth < bestDepth) {
                bestDepth = depth;
                best = p;
            }
        }
        return best;
    }

    private static boolean isExampleOrFixturePath(String path) {
        if (path == null) return false;
        String lower = "/" + path.toLowerCase(Locale.ROOT) + "/";
        return lower.contains("/examples/") || lower.contains("/example/")
                || lower.contains("/samples/") || lower.contains("/sample/")
                || lower.contains("/test-fixtures/") || lower.contains("/fixtures/")
                || lower.contains("/archetype-resources/");
    }

    private static int countSlashes(String path) {
        int count = 0;
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '/') count++;
        }
        return count;
    }

    private static String dirOf(String path) {
        if (path == null || !path.contains("/")) {
            return ".";
        }
        return path.substring(0, path.lastIndexOf('/'));
    }

    private static boolean hasWrapperInDirOrRoot(List<String> paths, String dir, String unixName, String winName) {
        String prefix = ".".equals(dir) ? "" : dir + "/";
        for (String p : paths) {
            if (p == null) continue;
            if (p.equals(prefix + unixName) || p.equals(prefix + winName)
                    || p.equals(unixName) || p.equals(winName)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, String> parsePackageJsonScripts(String pkgContent) {
        if (pkgContent == null || pkgContent.isBlank()) {
            return Collections.emptyMap();
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(pkgContent);
            JsonNode scripts = root.get("scripts");
            if (scripts != null && scripts.isObject()) {
                Map<String, String> result = new LinkedHashMap<>();
                scripts.fields().forEachRemaining(e -> {
                    if (e.getValue().isTextual()) {
                        result.put(e.getKey(), e.getValue().asText());
                    }
                });
                return result;
            }
        } catch (Exception ignored) {
        }
        return Collections.emptyMap();
    }

    private static boolean isPlaceholderNpmTest(String script) {
        return script != null && script.toLowerCase(Locale.ROOT).contains("no test specified");
    }

    private static String findContent(Map<String, String> contents, String exactPath, String fallbackName) {
        if (exactPath != null && contents.containsKey(exactPath)) {
            return contents.get(exactPath);
        }
        return contents.get(fallbackName);
    }

    private static String baseName(String path) {
        int idx = path.lastIndexOf('/');
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    private static boolean isCiWorkflowPath(String path) {
        return path.startsWith(".github/workflows/") && (path.endsWith(".yml") || path.endsWith(".yaml"));
    }

    public static void validateCommand(String fieldName, String command) {
        if (command == null || command.isBlank()) {
            return;
        }
        String trimmed = command.trim();
        if (trimmed.length() > 500) {
            throw new IllegalArgumentException(fieldName + " must not exceed 500 characters");
        }
        if (SHELL_INJECTION_PATTERN.matcher(trimmed).find()) {
            throw new IllegalArgumentException(fieldName + " contains prohibited shell metacharacters");
        }
    }

    public static void validateDockerfilePath(String dockerfilePath) {
        if (dockerfilePath == null || dockerfilePath.isBlank()) {
            return;
        }
        String trimmed = dockerfilePath.trim();
        if (trimmed.contains("..") || trimmed.startsWith("/") || trimmed.startsWith("\\")) {
            throw new IllegalArgumentException("Dockerfile path must be a safe relative path without '..'");
        }
        if (!trimmed.matches("^[a-zA-Z0-9._/-]+$")) {
            throw new IllegalArgumentException("Dockerfile path contains invalid characters");
        }
    }

    public static void validateDockerImage(String imageName, String imageTag) {
        if (imageName != null && !imageName.isBlank()) {
            String clean = imageName.trim().toLowerCase(Locale.ROOT);
            if (!DOCKER_IMAGE_NAME_PATTERN.matcher(clean).matches()) {
                throw new IllegalArgumentException("Docker image name contains invalid characters");
            }
        }
        if (imageTag != null && !imageTag.isBlank()) {
            if (!DOCKER_TAG_PATTERN.matcher(imageTag.trim()).matches()) {
                throw new IllegalArgumentException("Docker image tag contains invalid characters");
            }
        }
    }

    public static String sanitizeDockerImageName(String repoFullName) {
        if (repoFullName == null || repoFullName.isBlank()) {
            return "cicd-app";
        }
        String normalized = repoFullName.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._/-]", "-");
        while (normalized.startsWith("-") || normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized.isEmpty() ? "cicd-app" : normalized;
    }
}
