package com.shwetraj.merchant.service;

import com.shwetraj.merchant.dto.MerchantCreateRequestDTO;
import com.shwetraj.merchant.dto.MerchantResponseDTO;
import com.shwetraj.merchant.dto.MerchantStatusUpdateRequestDTO;
import com.shwetraj.merchant.dto.MerchantUpdateRequestDTO;
import com.shwetraj.merchant.entity.MerchantStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/**
 * Service contract for merchant/tenant management.
 *
 * Implemented by Shwet Raj
 */
public interface MerchantService {

    MerchantResponseDTO createMerchant(MerchantCreateRequestDTO request);

    MerchantResponseDTO updateMerchant(Long id, MerchantUpdateRequestDTO request);

    MerchantResponseDTO updateMerchantStatus(Long id, MerchantStatusUpdateRequestDTO request);

    MerchantResponseDTO getMerchantById(Long id);

    Page<MerchantResponseDTO> getAllMerchants(Pageable pageable);

    Page<MerchantResponseDTO> getMerchantsByStatus(MerchantStatus status, Pageable pageable);

    /**
     * Asserts the merchant exists and is ACTIVE.
     * Called by downstream services before accepting tenant-scoped operations.
     *
     * @throws com.shwetraj.merchant.exception.MerchantException if not ACTIVE
     */
    void validateMerchantActive(Long merchantId);
}
