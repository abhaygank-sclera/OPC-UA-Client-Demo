package io.sclera.mockvdms.repositories;

import io.sclera.mockvdms.models.Vdms;
import org.springframework.data.jpa.repository.JpaRepository;

public interface VdmsRepository extends JpaRepository<Vdms, String> {}
