package io.sclera.mockvdms.models;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.math.BigInteger;

/**
 * L3 of the OPC UA edge schema: one monitored point. {@code value}, {@code status_code} and {@code
 * source_timestamp} are the hot path, written for every reading.
 *
 * <p>Changes from the reference: {@code opcua_configuration_id} and {@code node_id} are stored, and
 * the unique key is (opcua_configuration_id, node_key) with node_key = SHA-256(node_id), so a reading
 * (configuration from its header, nodeId from its body) finds its row without a lookup.
 */
@Entity
@Table(name = "opcua_asset_attributes",
    uniqueConstraints = @UniqueConstraint(name = "uk_opcua_attr", columnNames = {"opcua_configuration_id", "node_key"}),
    indexes = @Index(name = "ix_opcua_attr_active", columnList = "opcua_asset_id, is_active"))
public class OpcuaAssetAttributes {

  @Id
  private String id;

  @JsonIgnore
  @ManyToOne
  @JoinColumn(name = "opcua_asset_id", nullable = false)
  private OpcuaAsset opcua_asset;

  @JsonIgnore
  @ManyToOne
  @JoinColumn(name = "opcua_configuration_id", nullable = false)
  private OpcuaConfiguration opcua_configuration;

  @Column(columnDefinition = "CHAR(64)", nullable = false)
  private String node_key;

  @Column(length = 1024, nullable = false)
  private String node_id;

  @Column(length = 512, nullable = false)
  private String namespace_uri;

  @Column(length = 1024, nullable = false)
  private String browse_path;

  private String cached_node_id;

  @Column(columnDefinition = "VARCHAR(16) NOT NULL DEFAULT 'DataChange'")
  private String item_type = "DataChange";

  @Column(columnDefinition = "SMALLINT NOT NULL DEFAULT 13")
  private Integer attribute_id = 13;

  @Column(length = 64)
  private String data_type;

  @Column(columnDefinition = "LONGTEXT")
  private String value;

  @Column(length = 64)
  private String status_code;

  @Column(columnDefinition = "DECIMAL(19,0)")
  private BigInteger source_timestamp;

  @Column(columnDefinition = "JSON")
  private String node_info;

  @Column(columnDefinition = "JSON")
  private String monitoring_options;

  private String name;

  private String display_name;

  @Column(length = 64)
  private String unit;

  @Column(columnDefinition = "VARCHAR(255) DEFAULT 'generic'")
  private String category = "generic";

  @Column(columnDefinition = "VARCHAR(255) DEFAULT 'generic'")
  private String sub_category = "generic";

  @Column(columnDefinition = "TINYINT(1) DEFAULT 1")
  private Boolean is_active = true;

  @Column(columnDefinition = "DECIMAL(19,0)")
  private BigInteger timestamp;

  public String getId() { return id; }
  public void setId(String id) { this.id = id; }
  public OpcuaAsset getOpcua_asset() { return opcua_asset; }
  public void setOpcua_asset(OpcuaAsset opcua_asset) { this.opcua_asset = opcua_asset; }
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
  public String getCached_node_id() { return cached_node_id; }
  public void setCached_node_id(String cached_node_id) { this.cached_node_id = cached_node_id; }
  public String getItem_type() { return item_type; }
  public void setItem_type(String item_type) { this.item_type = item_type; }
  public Integer getAttribute_id() { return attribute_id; }
  public void setAttribute_id(Integer attribute_id) { this.attribute_id = attribute_id; }
  public String getData_type() { return data_type; }
  public void setData_type(String data_type) { this.data_type = data_type; }
  public String getValue() { return value; }
  public void setValue(String value) { this.value = value; }
  public String getStatus_code() { return status_code; }
  public void setStatus_code(String status_code) { this.status_code = status_code; }
  public BigInteger getSource_timestamp() { return source_timestamp; }
  public void setSource_timestamp(BigInteger source_timestamp) { this.source_timestamp = source_timestamp; }
  public String getNode_info() { return node_info; }
  public void setNode_info(String node_info) { this.node_info = node_info; }
  public String getMonitoring_options() { return monitoring_options; }
  public void setMonitoring_options(String monitoring_options) { this.monitoring_options = monitoring_options; }
  public String getName() { return name; }
  public void setName(String name) { this.name = name; }
  public String getDisplay_name() { return display_name; }
  public void setDisplay_name(String display_name) { this.display_name = display_name; }
  public String getUnit() { return unit; }
  public void setUnit(String unit) { this.unit = unit; }
  public String getCategory() { return category; }
  public void setCategory(String category) { this.category = category; }
  public String getSub_category() { return sub_category; }
  public void setSub_category(String sub_category) { this.sub_category = sub_category; }
  public Boolean getIs_active() { return is_active; }
  public void setIs_active(Boolean is_active) { this.is_active = is_active; }
  public BigInteger getTimestamp() { return timestamp; }
  public void setTimestamp(BigInteger timestamp) { this.timestamp = timestamp; }
}
