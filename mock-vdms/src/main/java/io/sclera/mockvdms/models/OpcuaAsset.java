package io.sclera.mockvdms.models;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.math.BigInteger;

/**
 * L2 of the OPC UA edge schema: one onboarded Object node, a piece of equipment (or the parent node
 * of points that belong to no device).
 *
 * <p>Change from the reference: {@code node_id} (the client's {@code nsu=} NodeId) is stored, and
 * {@code node_key} is SHA-256 of it. A configuration is one device with its parts, one
 * asset each: {@code parent_asset_id} links a part to the asset it is a part of (null for the device).
 */
@Entity
@Table(name = "opcua_asset",
    uniqueConstraints = @UniqueConstraint(name = "uk_opcua_asset", columnNames = {"opcua_configuration_id", "node_key"}))
public class OpcuaAsset {

  @Id
  private String id;

  @JsonIgnore
  @ManyToOne
  @JoinColumn(name = "opcua_configuration_id", nullable = false)
  private OpcuaConfiguration opcua_configuration;

  @Column(columnDefinition = "CHAR(64)", nullable = false)
  private String node_key;

  @Column(length = 1024)
  private String node_id;

  @Column(length = 512, nullable = false)
  private String namespace_uri;

  @Column(length = 1024, nullable = false)
  private String browse_path;

  /** The asset this one is a part of; null for the configuration's device. Not in the edge schema. */
  @Column(length = 36)
  private String parent_asset_id;

  private String cached_node_id;

  private String name;

  private String user_data_name;

  @Column(columnDefinition = "VARCHAR(255) DEFAULT 'generic'")
  private String category = "generic";

  @Column(columnDefinition = "JSON")
  private String node_info;

  @Column(columnDefinition = "TINYINT(1) DEFAULT 1")
  private Boolean is_active = true;

  @Column(columnDefinition = "DECIMAL(19,0)")
  private BigInteger timestamp;

  public String getId() { return id; }
  public void setId(String id) { this.id = id; }
  public OpcuaConfiguration getOpcua_configuration() { return opcua_configuration; }
  public void setOpcua_configuration(OpcuaConfiguration opcua_configuration) { this.opcua_configuration = opcua_configuration; }
  public String getNode_key() { return node_key; }
  public void setNode_key(String node_key) { this.node_key = node_key; }
  public String getNode_id() { return node_id; }
  public void setNode_id(String node_id) { this.node_id = node_id; }
  public String getNamespace_uri() { return namespace_uri; }
  public void setNamespace_uri(String namespace_uri) { this.namespace_uri = namespace_uri; }
  public String getBrowse_path() { return browse_path; }
  public void setBrowse_path(String browse_path) { this.browse_path = browse_path; }
  public String getParent_asset_id() { return parent_asset_id; }
  public void setParent_asset_id(String parent_asset_id) { this.parent_asset_id = parent_asset_id; }
  public String getCached_node_id() { return cached_node_id; }
  public void setCached_node_id(String cached_node_id) { this.cached_node_id = cached_node_id; }
  public String getName() { return name; }
  public void setName(String name) { this.name = name; }
  public String getUser_data_name() { return user_data_name; }
  public void setUser_data_name(String user_data_name) { this.user_data_name = user_data_name; }
  public String getCategory() { return category; }
  public void setCategory(String category) { this.category = category; }
  public String getNode_info() { return node_info; }
  public void setNode_info(String node_info) { this.node_info = node_info; }
  public Boolean getIs_active() { return is_active; }
  public void setIs_active(Boolean is_active) { this.is_active = is_active; }
  public BigInteger getTimestamp() { return timestamp; }
  public void setTimestamp(BigInteger timestamp) { this.timestamp = timestamp; }
}
