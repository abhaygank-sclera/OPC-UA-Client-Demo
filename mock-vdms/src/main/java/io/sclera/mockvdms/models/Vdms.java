package io.sclera.mockvdms.models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.math.BigInteger;

/**
 * The VDMS this edge belongs to: the real {@code io.sclera.models.Vdms}, trimmed to the columns the
 * OPC UA tables need. Only here so {@code opcua_configuration.vdms_id} has its foreign key.
 */
@Entity
public class Vdms {

  @Id
  @Column(length = 64)
  private String id;

  @Column(length = 128)
  private String property_name;

  @Column(length = 16)
  private String activation_status;

  @Column(length = 8)
  private Integer status;

  @Column(length = 128)
  private String timezone;

  @Column
  private BigInteger creation_timestamp;

  public Vdms() {
    super();
  }

  public Vdms(String id) {
    super();
    this.id = id;
  }

  public String getId() { return id; }
  public void setId(String id) { this.id = id; }
  public String getProperty_name() { return property_name; }
  public void setProperty_name(String property_name) { this.property_name = property_name; }
  public String getActivation_status() { return activation_status; }
  public void setActivation_status(String activation_status) { this.activation_status = activation_status; }
  public Integer getStatus() { return status; }
  public void setStatus(Integer status) { this.status = status; }
  public String getTimezone() { return timezone; }
  public void setTimezone(String timezone) { this.timezone = timezone; }
  public BigInteger getCreation_timestamp() { return creation_timestamp; }
  public void setCreation_timestamp(BigInteger creation_timestamp) { this.creation_timestamp = creation_timestamp; }
}
