package com.platform.cicd.build.orchestration;

import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Registry of available {@link BuildExecutionAdapter} instances.
 *
 * <p>Enforces server-controlled engine selection and prevents untrusted client selection.
 */
@Component
public class BuildExecutionAdapterRegistry {

    private final Map<BuildEngineType, BuildExecutionAdapter> adapters = new EnumMap<>(BuildEngineType.class);

    public BuildExecutionAdapterRegistry(List<BuildExecutionAdapter> adapterList) {
        if (adapterList != null) {
            for (BuildExecutionAdapter adapter : adapterList) {
                if (adapter != null && adapter.getEngineType() != null) {
                    adapters.put(adapter.getEngineType(), adapter);
                }
            }
        }
    }

    /**
     * Retrieves the adapter for the requested engine type if registered.
     */
    public Optional<BuildExecutionAdapter> getAdapter(BuildEngineType engineType) {
        if (engineType == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(adapters.get(engineType));
    }

    /**
     * Checks if an adapter for the engine type is registered and reports available.
     */
    public boolean isAvailable(BuildEngineType engineType) {
        return getAdapter(engineType)
                .map(BuildExecutionAdapter::isAvailable)
                .orElse(false);
    }
}

