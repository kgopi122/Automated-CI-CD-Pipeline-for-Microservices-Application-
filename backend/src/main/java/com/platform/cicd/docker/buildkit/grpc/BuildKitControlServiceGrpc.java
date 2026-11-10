package com.platform.cicd.docker.buildkit.grpc;

import io.grpc.MethodDescriptor;
import io.grpc.protobuf.ProtoUtils;
import moby.buildkit.v1.*;

/**
 * Official gRPC Service descriptor for BuildKit Control service (moby.buildkit.v1.Control).
 *
 * <p>Uses official Protocol Buffers message classes derived directly from BuildKit v0.18.2
 * {@code api/services/control/control.proto} definitions, providing binary protobuf wire compatibility.
 */
public final class BuildKitControlServiceGrpc {

    public static final String SERVICE_NAME = "moby.buildkit.v1.Control";
    public static final String METHOD_SOLVE_NAME = "Solve";
    public static final String METHOD_INFO_NAME = "Info";
    public static final String METHOD_DISK_USAGE_NAME = "DiskUsage";

    /**
     * UNARY RPC for building LLB graphs and frontends: moby.buildkit.v1.Control/Solve
     */
    public static final MethodDescriptor<SolveRequest, SolveResponse> METHOD_SOLVE =
            MethodDescriptor.<SolveRequest, SolveResponse>newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE_NAME, METHOD_SOLVE_NAME))
                    .setSampledToLocalTracing(true)
                    .setRequestMarshaller(ProtoUtils.marshaller(SolveRequest.getDefaultInstance()))
                    .setResponseMarshaller(ProtoUtils.marshaller(SolveResponse.getDefaultInstance()))
                    .build();

    /**
     * UNARY RPC for inspecting daemon version and metadata: moby.buildkit.v1.Control/Info
     */
    public static final MethodDescriptor<InfoRequest, InfoResponse> METHOD_INFO =
            MethodDescriptor.<InfoRequest, InfoResponse>newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE_NAME, METHOD_INFO_NAME))
                    .setSampledToLocalTracing(true)
                    .setRequestMarshaller(ProtoUtils.marshaller(InfoRequest.getDefaultInstance()))
                    .setResponseMarshaller(ProtoUtils.marshaller(InfoResponse.getDefaultInstance()))
                    .build();

    /**
     * UNARY RPC for inspecting daemon cache and disk usage: moby.buildkit.v1.Control/DiskUsage
     */
    public static final MethodDescriptor<DiskUsageRequest, DiskUsageResponse> METHOD_DISK_USAGE =
            MethodDescriptor.<DiskUsageRequest, DiskUsageResponse>newBuilder()
                    .setType(MethodDescriptor.MethodType.UNARY)
                    .setFullMethodName(MethodDescriptor.generateFullMethodName(SERVICE_NAME, METHOD_DISK_USAGE_NAME))
                    .setSampledToLocalTracing(true)
                    .setRequestMarshaller(ProtoUtils.marshaller(DiskUsageRequest.getDefaultInstance()))
                    .setResponseMarshaller(ProtoUtils.marshaller(DiskUsageResponse.getDefaultInstance()))
                    .build();

    private BuildKitControlServiceGrpc() {}
}
