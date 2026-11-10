package com.platform.cicd.docker.buildkit.grpc;

import io.grpc.MethodDescriptor;
import io.grpc.protobuf.ProtoUtils;
import moby.buildkit.v1.SolveRequest;
import moby.buildkit.v1.SolveResponse;

/**
 * Official gRPC method marshallers for BuildKit Control.Solve payloads.
 *
 * <p><strong>ARCHITECTURAL WIRE COMPATIBILITY INVARIANT:</strong>
 * The official BuildKit daemon ({@code buildkitd}) expects binary Protocol Buffers wire encoding
 * (content-type {@code application/grpc+proto}), not JSON text encoding. Custom Jackson marshallers
 * are wire-incompatible with BuildKit's gRPC server and result in deserialization errors.
 *
 * <p>This class delegates to {@link ProtoUtils#marshaller(com.google.protobuf.Message)} backed by
 * the generated {@link SolveRequest} and {@link SolveResponse} protobuf message definitions.
 */
public final class BuildKitGrpcMarshallers {

    private BuildKitGrpcMarshallers() {}

    /**
     * Official Protobuf binary marshaller for moby.buildkit.v1.SolveRequest.
     */
    public static MethodDescriptor.Marshaller<SolveRequest> requestMarshaller() {
        return ProtoUtils.marshaller(SolveRequest.getDefaultInstance());
    }

    /**
     * Official Protobuf binary marshaller for moby.buildkit.v1.SolveResponse.
     */
    public static MethodDescriptor.Marshaller<SolveResponse> responseMarshaller() {
        return ProtoUtils.marshaller(SolveResponse.getDefaultInstance());
    }
}
