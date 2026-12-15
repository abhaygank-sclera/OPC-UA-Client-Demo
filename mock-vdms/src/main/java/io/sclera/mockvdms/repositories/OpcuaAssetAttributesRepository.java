package io.sclera.mockvdms.repositories;

import io.sclera.mockvdms.models.OpcuaAssetAttributes;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OpcuaAssetAttributesRepository extends JpaRepository<OpcuaAssetAttributes, String> {

  @Query("SELECT p FROM OpcuaAssetAttributes p WHERE p.opcua_configuration.id = :configurationId")
  List<OpcuaAssetAttributes> findByConfiguration(@Param("configurationId") String configurationId);

  /** The NodeIds of the points that reach the push: active, and on an active asset. */
  @Query("SELECT p.node_id FROM OpcuaAssetAttributes p WHERE p.opcua_configuration.id = :configurationId "
      + "AND p.is_active = true AND p.opcua_asset.is_active = true ORDER BY p.browse_path")
  List<String> activeNodeIds(@Param("configurationId") String configurationId);

  @Modifying
  @Query("DELETE FROM OpcuaAssetAttributes p WHERE p.opcua_configuration.id = :configurationId")
  int deleteByConfiguration(@Param("configurationId") String configurationId);
}
