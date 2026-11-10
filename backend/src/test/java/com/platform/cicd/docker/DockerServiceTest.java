package com.platform.cicd.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.ListImagesCmd;
import com.github.dockerjava.api.command.PingCmd;
import com.github.dockerjava.api.command.VersionCmd;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Image;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Version;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DockerServiceTest {

    @Mock
    private DockerClient dockerClient;

    @Mock
    private PingCmd pingCmd;

    @Mock
    private VersionCmd versionCmd;

    @Mock
    private InfoCmd infoCmd;

    @Mock
    private ListImagesCmd listImagesCmd;

    @Mock
    private InspectImageCmd inspectImageCmd;

    private DockerProperties properties;
    private DockerService dockerService;

    @BeforeEach
    void setUp() {
        properties = new DockerProperties();
        properties.setEnabled(true);
        properties.setConnectTimeoutMs(5000);
        properties.setResponseTimeoutMs(30000);

        dockerService = new DockerService(dockerClient, properties);
    }

    @Test
    @DisplayName("Should return true when Docker daemon responds to ping")
    void isConnected_Success() {
        when(dockerClient.pingCmd()).thenReturn(pingCmd);
        doNothing().when(pingCmd).exec();

        assertTrue(dockerService.isConnected());
        verify(dockerClient).pingCmd();
        verify(pingCmd).exec();
    }

    @Test
    @DisplayName("Should return false when Docker daemon is unavailable or unreachable")
    void isConnected_DaemonUnavailable() {
        when(dockerClient.pingCmd()).thenReturn(pingCmd);
        doThrow(new DockerClientException("Cannot connect to Docker daemon")).when(pingCmd).exec();

        assertFalse(dockerService.isConnected());
    }

    @Test
    @DisplayName("Should return false when Docker integration is disabled")
    void isConnected_WhenDisabled() {
        properties.setEnabled(false);

        assertFalse(dockerService.isConnected());
        verifyNoInteractions(dockerClient);
    }

    @Test
    @DisplayName("Should retrieve and map Docker server version successfully")
    void getVersion_Success() {
        Version version = mock(Version.class);
        when(version.getVersion()).thenReturn("24.0.7");
        when(version.getApiVersion()).thenReturn("1.43");
        when(version.getMinAPIVersion()).thenReturn("1.12");
        when(version.getGitCommit()).thenReturn("afdd53b");
        when(version.getGoVersion()).thenReturn("go1.20.10");
        when(version.getOperatingSystem()).thenReturn("linux");
        when(version.getArch()).thenReturn("amd64");
        when(version.getKernelVersion()).thenReturn("5.15.0");
        when(version.getBuildTime()).thenReturn("2023-10-26T09:08:00");
        when(version.getExperimental()).thenReturn(false);

        when(dockerClient.versionCmd()).thenReturn(versionCmd);
        when(versionCmd.exec()).thenReturn(version);

        DockerVersionInfo info = dockerService.getVersion();

        assertNotNull(info);
        assertEquals("24.0.7", info.getVersion());
        assertEquals("1.43", info.getApiVersion());
        assertEquals("1.12", info.getMinApiVersion());
        assertEquals("afdd53b", info.getGitCommit());
        assertEquals("go1.20.10", info.getGoVersion());
        assertEquals("linux", info.getOs());
        assertEquals("amd64", info.getArch());
        assertEquals("5.15.0", info.getKernelVersion());
        assertEquals("2023-10-26T09:08:00", info.getBuildTime());
        assertFalse(info.getExperimental());
    }

    @Test
    @DisplayName("Should throw DockerConnectionException when version retrieval fails due to daemon error")
    void getVersion_DaemonError() {
        when(dockerClient.versionCmd()).thenReturn(versionCmd);
        when(versionCmd.exec()).thenThrow(new RuntimeException("Connection refused"));

        assertThrows(DockerConnectionException.class, () -> dockerService.getVersion());
    }

    @Test
    @DisplayName("Should throw DockerDisabledException when getVersion is called with Docker disabled")
    void getVersion_WhenDisabled() {
        properties.setEnabled(false);

        assertThrows(DockerDisabledException.class, () -> dockerService.getVersion());
        verifyNoInteractions(dockerClient);
    }

    @Test
    @DisplayName("Should retrieve and map Docker daemon info successfully")
    void getInfo_Success() {
        Info info = mock(Info.class);
        when(info.getId()).thenReturn("daemon-id-123");
        when(info.getName()).thenReturn("docker-desktop");
        when(info.getOperatingSystem()).thenReturn("Ubuntu 22.04 LTS");
        when(info.getOsType()).thenReturn("linux");
        when(info.getArchitecture()).thenReturn("x86_64");
        when(info.getContainers()).thenReturn(10);
        when(info.getContainersRunning()).thenReturn(3);
        when(info.getContainersPaused()).thenReturn(1);
        when(info.getContainersStopped()).thenReturn(6);
        when(info.getImages()).thenReturn(25);
        when(info.getServerVersion()).thenReturn("24.0.7");
        when(info.getDockerRootDir()).thenReturn("/var/lib/docker");
        when(info.getMemTotal()).thenReturn(16000000000L);
        when(info.getNCPU()).thenReturn(8);
        when(info.getDriver()).thenReturn("overlay2");
        when(info.getMemoryLimit()).thenReturn(true);
        when(info.getSwapLimit()).thenReturn(true);
        when(info.getCpuCfsPeriod()).thenReturn(true);
        when(info.getCpuCfsQuota()).thenReturn(true);
        when(info.getOomKillDisable()).thenReturn(true);

        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenReturn(info);

        DockerDaemonInfo daemonInfo = dockerService.getInfo();

        assertNotNull(daemonInfo);
        assertEquals("daemon-id-123", daemonInfo.getId());
        assertEquals("docker-desktop", daemonInfo.getName());
        assertEquals("Ubuntu 22.04 LTS", daemonInfo.getOperatingSystem());
        assertEquals("linux", daemonInfo.getOsType());
        assertEquals("x86_64", daemonInfo.getArchitecture());
        assertEquals(10, daemonInfo.getContainers());
        assertEquals(3, daemonInfo.getContainersRunning());
        assertEquals(1, daemonInfo.getContainersPaused());
        assertEquals(6, daemonInfo.getContainersStopped());
        assertEquals(25, daemonInfo.getImages());
        assertEquals("24.0.7", daemonInfo.getServerVersion());
        assertEquals("/var/lib/docker", daemonInfo.getRootDir());
        assertEquals(16000000000L, daemonInfo.getMemTotal());
        assertEquals(8, daemonInfo.getNcpu());
        assertEquals("overlay2", daemonInfo.getDriver());
        assertTrue(daemonInfo.getMemoryLimit());
        assertTrue(daemonInfo.getSwapLimit());
        assertTrue(daemonInfo.getCpuCfsPeriod());
        assertTrue(daemonInfo.getCpuCfsQuota());
        assertTrue(daemonInfo.getOomKillDisable());
    }

    @Test
    @DisplayName("Should throw DockerConnectionException when daemon info retrieval fails")
    void getInfo_DaemonError() {
        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenThrow(new RuntimeException("Daemon socket broken"));

        assertThrows(DockerConnectionException.class, () -> dockerService.getInfo());
    }

    @Test
    @DisplayName("Should throw DockerDisabledException when getInfo is called with Docker disabled")
    void getInfo_WhenDisabled() {
        properties.setEnabled(false);

        assertThrows(DockerDisabledException.class, () -> dockerService.getInfo());
        verifyNoInteractions(dockerClient);
    }

    @Test
    @DisplayName("Should list available Docker images and map metadata")
    void listImages_Success() {
        Image image1 = mock(Image.class);
        when(image1.getId()).thenReturn("sha256:1111");
        when(image1.getRepoTags()).thenReturn(new String[]{"app:1.0", "app:latest"});
        when(image1.getCreated()).thenReturn(1700000000L);
        when(image1.getSize()).thenReturn(250000000L);
        when(image1.getVirtualSize()).thenReturn(250000000L);

        Image image2 = mock(Image.class);
        when(image2.getId()).thenReturn("sha256:2222");
        when(image2.getRepoTags()).thenReturn(new String[]{"redis:alpine"});
        when(image2.getCreated()).thenReturn(1700005000L);
        when(image2.getSize()).thenReturn(50000000L);
        when(image2.getVirtualSize()).thenReturn(50000000L);

        when(dockerClient.listImagesCmd()).thenReturn(listImagesCmd);
        when(listImagesCmd.withShowAll(anyBoolean())).thenReturn(listImagesCmd);
        when(listImagesCmd.exec()).thenReturn(List.of(image1, image2));

        List<DockerImageSummary> images = dockerService.listImages();

        assertEquals(2, images.size());
        assertEquals("sha256:1111", images.get(0).getId());
        assertEquals(List.of("app:1.0", "app:latest"), images.get(0).getRepoTags());
        assertEquals(250000000L, images.get(0).getSize());
        assertEquals("sha256:2222", images.get(1).getId());
        assertEquals(List.of("redis:alpine"), images.get(1).getRepoTags());
    }

    @Test
    @DisplayName("Should return empty list when no images are present on daemon")
    void listImages_Empty() {
        when(dockerClient.listImagesCmd()).thenReturn(listImagesCmd);
        when(listImagesCmd.withShowAll(anyBoolean())).thenReturn(listImagesCmd);
        when(listImagesCmd.exec()).thenReturn(Collections.emptyList());

        List<DockerImageSummary> images = dockerService.listImages();

        assertNotNull(images);
        assertTrue(images.isEmpty());
    }

    @Test
    @DisplayName("Should throw DockerConnectionException when image listing fails")
    void listImages_DaemonError() {
        when(dockerClient.listImagesCmd()).thenReturn(listImagesCmd);
        when(listImagesCmd.withShowAll(anyBoolean())).thenReturn(listImagesCmd);
        when(listImagesCmd.exec()).thenThrow(new RuntimeException("I/O error reading daemon response"));

        assertThrows(DockerConnectionException.class, () -> dockerService.listImages());
    }

    @Test
    @DisplayName("Should throw DockerDisabledException when listImages is called with Docker disabled")
    void listImages_WhenDisabled() {
        properties.setEnabled(false);

        assertThrows(DockerDisabledException.class, () -> dockerService.listImages());
        verifyNoInteractions(dockerClient);
    }

    @Test
    @DisplayName("Should return true when image inspection confirms image exists")
    void imageExists_Found() {
        InspectImageResponse inspectResponse = mock(InspectImageResponse.class);
        when(inspectResponse.getId()).thenReturn("sha256:abcd1234");

        when(dockerClient.inspectImageCmd("my-app:1.0")).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectResponse);

        assertTrue(dockerService.imageExists("my-app:1.0"));
        verify(dockerClient).inspectImageCmd("my-app:1.0");
    }

    @Test
    @DisplayName("Should return false when Docker daemon returns NotFoundException for missing image")
    void imageExists_NotFound() {
        when(dockerClient.inspectImageCmd("nonexistent:tag")).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenThrow(new NotFoundException("No such image: nonexistent:tag"));

        assertFalse(dockerService.imageExists("nonexistent:tag"));
    }

    @Test
    @DisplayName("Should reject invalid or unsafe image names")
    void imageExists_Validation() {
        assertThrows(IllegalArgumentException.class, () -> dockerService.imageExists(null));
        assertThrows(IllegalArgumentException.class, () -> dockerService.imageExists(""));
        assertThrows(IllegalArgumentException.class, () -> dockerService.imageExists("   "));
        assertThrows(IllegalArgumentException.class, () -> dockerService.imageExists("image with spaces:tag"));
        assertThrows(IllegalArgumentException.class, () -> dockerService.imageExists("image;rm -rf /"));
        assertThrows(IllegalArgumentException.class, () -> dockerService.imageExists("image\ntag"));
    }

    @Test
    @DisplayName("Should throw DockerConnectionException when imageExists inspection encounters daemon error")
    void imageExists_DaemonError() {
        when(dockerClient.inspectImageCmd("my-app:1.0")).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenThrow(new RuntimeException("Connection reset by peer"));

        assertThrows(DockerConnectionException.class, () -> dockerService.imageExists("my-app:1.0"));
    }

    @Test
    @DisplayName("Should throw DockerDisabledException when imageExists is called with Docker disabled")
    void imageExists_WhenDisabled() {
        properties.setEnabled(false);

        assertThrows(DockerDisabledException.class, () -> dockerService.imageExists("my-app:1.0"));
        verifyNoInteractions(dockerClient);
    }
}

