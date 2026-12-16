package io.sclera.mockvdms.models;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/**
 * L1 of the OPC UA edge schema: one folder of an OPC UA server, with the connection settings.
 *
 * <p>Mock change: the real schema has a unique key on (vdms_id, endpoint_url), one configuration
 * per server. Here a configuration is one folder, so several share a server and the key is gone.
 *
 * <p>Mock simplification: the password is stored as typed. The real VDMS encrypts it, and
 * security_material, with {@code @Convert(MqttSecretConverter)}.
 */
@Entity
@Table(name = "opcua_configuration")
public class OpcuaConfiguration {

  @Id
  private String id;

  @Column(nullable = false)
  private String name;

  @JsonIgnore
  @ManyToOne
  private Vdms vdms;

  @Column(length = 512, nullable = false)
  private String endpoint_url;

  @Column(nullable = false)
  private String security_policy_uri;

  @Column(length = 16, nullable = false)
  private String message_security_mode;

  @Column(length = 16, nullable = false)
  private String user_token_type;

  private String username;

  @JsonIgnore
  @Column(columnDefinition = "TEXT")
  private String password;

  @JsonIgnore
  @Column(columnDefinition = "TEXT")
  private String security_material;

  @Column(columnDefinition = "JSON")
  private String connection_options;

  @Column(columnDefinition = "TINYINT(1) DEFAULT 0")
  private Boolean is_connected = false;

  public String getVdms_id() {
    return vdms == null ? null : vdms.getId();
  }

  public String getId() { return id; }
  public void setId(String id) { this.id = id; }
  public String getName() { return name; }
  public void setName(String name) { this.name = name; }
  public Vdms getVdms() { return vdms; }
  public void setVdms(Vdms vdms) { this.vdms = vdms; }
  public String getEndpoint_url() { return endpoint_url; }
  public void setEndpoint_url(String endpoint_url) { this.endpoint_url = endpoint_url; }
  public String getSecurity_policy_uri() { return security_policy_uri; }
  public void setSecurity_policy_uri(String security_policy_uri) { this.security_policy_uri = security_policy_uri; }
  public String getMessage_security_mode() { return message_security_mode; }
  public void setMessage_security_mode(String message_security_mode) { this.message_security_mode = message_security_mode; }
  public String getUser_token_type() { return user_token_type; }
  public void setUser_token_type(String user_token_type) { this.user_token_type = user_token_type; }
  public String getUsername() { return username; }
  public void setUsername(String username) { this.username = username; }
  public String getPassword() { return password; }
  public void setPassword(String password) { this.password = password; }
  public String getSecurity_material() { return security_material; }
  public void setSecurity_material(String security_material) { this.security_material = security_material; }
  public String getConnection_options() { return connection_options; }
  public void setConnection_options(String connection_options) { this.connection_options = connection_options; }
  public Boolean getIs_connected() { return is_connected; }
  public void setIs_connected(Boolean is_connected) { this.is_connected = is_connected; }
}
