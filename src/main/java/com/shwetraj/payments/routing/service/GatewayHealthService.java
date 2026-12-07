package com.shwetraj.payments.routing.service;

import com.shwetraj.payments.routing.dto.GatewayHealthResponseDTO;
import com.shwetraj.payments.routing.dto.GatewayHealthUpdateRequestDTO;

import java.util.List;

public interface GatewayHealthService {

    GatewayHealthResponseDTO getHealthSnapshot(String gatewayName);

    List<GatewayHealthResponseDTO> getAllHealthSnapshots();

    GatewayHealthResponseDTO updateGatewayHealth(String gatewayName, GatewayHealthUpdateRequestDTO request);
}
