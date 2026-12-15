package io.sclera.mockvdms.repositories;

import io.sclera.mockvdms.models.OpcuaAsset;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OpcuaAssetRepository extends JpaRepository<OpcuaAsset, String> {

  @Query("SELECT a FROM OpcuaAsset a WHERE a.opcua_configuration.id = :configurationId")
  List<OpcuaAsset> findByConfiguration(@Param("configurationId") String configurationId);

  @Modifying
  @Query("DELETE FROM OpcuaAsset a WHERE a.opcua_configuration.id = :configurationId")
  int deleteByConfiguration(@Param("configurationId") String configurationId);
}
