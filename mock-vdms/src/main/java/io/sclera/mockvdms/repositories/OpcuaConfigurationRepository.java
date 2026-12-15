package io.sclera.mockvdms.repositories;

import io.sclera.mockvdms.models.OpcuaConfiguration;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OpcuaConfigurationRepository extends JpaRepository<OpcuaConfiguration, String> {

  @Query("SELECT c FROM OpcuaConfiguration c WHERE c.vdms.id = :vdmsId ORDER BY c.name")
  List<OpcuaConfiguration> findByVdms(@Param("vdmsId") String vdmsId);

  @Query("SELECT COUNT(c) > 0 FROM OpcuaConfiguration c WHERE c.vdms.id = :vdmsId AND c.endpoint_url = :endpointUrl")
  boolean existsByEndpoint(@Param("vdmsId") String vdmsId, @Param("endpointUrl") String endpointUrl);
}
