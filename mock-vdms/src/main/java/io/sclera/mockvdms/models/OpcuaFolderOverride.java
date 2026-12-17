package io.sclera.mockvdms.models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigInteger;

/**
 * A user's word on one folder of an OPC UA server: a device folder or not, whatever the client's
 * rules say. It belongs to the server, not to a configuration, so it outlives them.
 *
 * <p>{@code id} is SHA-256 of VDMS, server and NodeId (a unique key over the columns themselves would
 * be longer than MySQL allows).
 */
@Entity
@Table(name = "opcua_folder_override")
public class OpcuaFolderOverride {

  @Id
  @Column(columnDefinition = "CHAR(64)")
  private String id;

  @Column(nullable = false)
  private String vdms_id;

  @Column(length = 1024, nullable = false)
  private String endpoint_url;

  @Column(length = 1024, nullable = false)
  private String node_id;

  /** DEVICE or SYSTEM. */
  @Column(length = 16, nullable = false)
  private String category;

  @Column(columnDefinition = "DECIMAL(19,0)")
  private BigInteger timestamp;

  public String getId() { return id; }
  public void setId(String id) { this.id = id; }
  public String getVdms_id() { return vdms_id; }
  public void setVdms_id(String vdms_id) { this.vdms_id = vdms_id; }
  public String getEndpoint_url() { return endpoint_url; }
  public void setEndpoint_url(String endpoint_url) { this.endpoint_url = endpoint_url; }
  public String getNode_id() { return node_id; }
  public void setNode_id(String node_id) { this.node_id = node_id; }
  public String getCategory() { return category; }
  public void setCategory(String category) { this.category = category; }
  public BigInteger getTimestamp() { return timestamp; }
  public void setTimestamp(BigInteger timestamp) { this.timestamp = timestamp; }
}
