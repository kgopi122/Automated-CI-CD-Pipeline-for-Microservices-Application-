package com.platform.cicd.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.common.GlobalExceptionHandler;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.security.CustomUserDetails;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRole;
import com.platform.cicd.user.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class PipelineControllerTest {

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private PipelineService pipelineService;

    @InjectMocks
    private PipelineController pipelineController;

    private CustomUserDetails mockPrincipal;
    private boolean injectPrincipal = true;

    @BeforeEach
    void setUp() {
        injectPrincipal = true;
        User user = User.builder()
                .id(1L)
                .publicId("usr-uuid-1")
                .username("john_doe")
                .email("john@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();
        mockPrincipal = new CustomUserDetails(user);

        mockMvc = MockMvcBuilders.standaloneSetup(pipelineController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    @Override
                    public boolean supportsParameter(MethodParameter parameter) {
                        return parameter.hasParameterAnnotation(AuthenticationPrincipal.class);
                    }

                    @Override
                    public Object resolveArgument(MethodParameter parameter,
                                                  ModelAndViewContainer mavContainer,
                                                  NativeWebRequest webRequest,
                                                  WebDataBinderFactory binderFactory) {
                        return injectPrincipal ? mockPrincipal : null;
                    }
                })
                .build();
    }

    @Test
    @DisplayName("GET /api/pipelines should return user pipelines")
    void testGetUserPipelines() throws Exception {
        Repository repo = Repository.builder().id(10L).fullName("user/repo").build();
        Pipeline pipeline = Pipeline.builder()
                .id(101L)
                .name("test-pipeline")
                .repository(repo)
                .triggerType(PipelineTriggerType.MANUAL)
                .status(PipelineStatus.IDLE)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        when(pipelineService.getUserPipelines(1L)).thenReturn(List.of(pipeline));

        mockMvc.perform(get("/api/pipelines"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(101))
                .andExpect(jsonPath("$[0].name").value("test-pipeline"))
                .andExpect(jsonPath("$[0].repositoryFullName").value("user/repo"))
                .andExpect(jsonPath("$[0].triggerType").value("MANUAL"));
    }

    @Test
    @DisplayName("POST /api/pipelines should create and return pipeline")
    void testCreatePipeline() throws Exception {
        CreatePipelineRequest request = new CreatePipelineRequest(10L, "ci-pipeline", PipelineTriggerType.PUSH);
        Repository repo = Repository.builder().id(10L).fullName("user/repo").build();
        Pipeline pipeline = Pipeline.builder()
                .id(102L)
                .name("ci-pipeline")
                .repository(repo)
                .triggerType(PipelineTriggerType.PUSH)
                .status(PipelineStatus.IDLE)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        when(pipelineService.createPipeline(eq(1L), eq(10L), eq("ci-pipeline"), eq(PipelineTriggerType.PUSH)))
                .thenReturn(pipeline);

        mockMvc.perform(post("/api/pipelines")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(102))
                .andExpect(jsonPath("$.name").value("ci-pipeline"))
                .andExpect(jsonPath("$.triggerType").value("PUSH"));
    }

    @Test
    @DisplayName("GET /api/pipelines/{id} should return single pipeline")
    void testGetPipeline() throws Exception {
        Repository repo = Repository.builder().id(10L).fullName("user/repo").build();
        Pipeline pipeline = Pipeline.builder()
                .id(101L)
                .name("test-pipeline")
                .repository(repo)
                .triggerType(PipelineTriggerType.MANUAL)
                .status(PipelineStatus.IDLE)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        when(pipelineService.getPipeline(1L, 101L)).thenReturn(pipeline);

        mockMvc.perform(get("/api/pipelines/101"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(101))
                .andExpect(jsonPath("$.name").value("test-pipeline"));
    }

    @Test
    @DisplayName("DELETE /api/pipelines/{id} should delete pipeline")
    void testDeletePipeline() throws Exception {
        mockMvc.perform(delete("/api/pipelines/101"))
                .andExpect(status().isNoContent());

        verify(pipelineService).deletePipeline(1L, 101L);
    }

    @Test
    @DisplayName("GET /api/pipelines without auth should return 401")
    void testUnauthenticatedAccessRejected() throws Exception {
        injectPrincipal = false;

        mockMvc.perform(get("/api/pipelines"))
                .andExpect(status().isUnauthorized());
    }
}
