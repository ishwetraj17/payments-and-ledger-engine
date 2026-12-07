package com.shwetraj.merchant.service.impl;

import com.shwetraj.membership.entity.User;
import com.shwetraj.membership.repository.UserRepository;
import com.shwetraj.merchant.dto.MerchantUserCreateRequestDTO;
import com.shwetraj.merchant.dto.MerchantUserResponseDTO;
import com.shwetraj.merchant.entity.MerchantAccount;
import com.shwetraj.merchant.entity.MerchantUser;
import com.shwetraj.merchant.entity.MerchantUserRole;
import com.shwetraj.merchant.exception.MerchantException;
import com.shwetraj.merchant.mapper.MerchantUserMapper;
import com.shwetraj.merchant.repository.MerchantAccountRepository;
import com.shwetraj.merchant.repository.MerchantUserRepository;
import com.shwetraj.merchant.service.MerchantUserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Implementation of {@link MerchantUserService}.
 *
 * Business rules:
 * - A user cannot be assigned to the same merchant twice
 * - The last OWNER of a merchant cannot be removed
 *
 * Implemented by Shwet Raj
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MerchantUserServiceImpl implements MerchantUserService {

    private final MerchantAccountRepository merchantAccountRepository;
    private final MerchantUserRepository merchantUserRepository;
    private final UserRepository userRepository;
    private final MerchantUserMapper merchantUserMapper;

    @Override
    @Transactional
    public MerchantUserResponseDTO addUserToMerchant(Long merchantId, MerchantUserCreateRequestDTO request) {
        log.info("Adding user {} to merchant {} with role {}", request.getUserId(), merchantId, request.getRole());

        MerchantAccount merchant = merchantAccountRepository.findById(merchantId)
                .orElseThrow(() -> MerchantException.merchantNotFound(merchantId));

        User user = userRepository.findById(request.getUserId())
                .orElseThrow(() -> MerchantException.userNotFound(request.getUserId()));

        if (merchantUserRepository.existsByMerchantIdAndUserId(merchantId, request.getUserId())) {
            throw MerchantException.duplicateUserAssignment(merchantId, request.getUserId());
        }

        MerchantUser merchantUser = MerchantUser.builder()
                .merchant(merchant)
                .user(user)
                .role(request.getRole())
                .build();

        MerchantUser saved = merchantUserRepository.save(merchantUser);
        log.info("User {} added to merchant {} as {}", request.getUserId(), merchantId, request.getRole());
        return merchantUserMapper.toResponseDTO(saved);
    }

    @Override
    @Transactional(readOnly = true)
    public List<MerchantUserResponseDTO> listMerchantUsers(Long merchantId) {
        if (!merchantAccountRepository.existsById(merchantId)) {
            throw MerchantException.merchantNotFound(merchantId);
        }
        return merchantUserRepository.findByMerchantId(merchantId)
                .stream()
                .map(merchantUserMapper::toResponseDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional
    public void removeUserFromMerchant(Long merchantId, Long userId) {
        log.info("Removing user {} from merchant {}", userId, merchantId);

        MerchantUser merchantUser = merchantUserRepository
                .findByMerchantIdAndUserId(merchantId, userId)
                .orElseThrow(() -> MerchantException.userNotInMerchant(merchantId, userId));

        // Prevent removal of the last OWNER
        if (merchantUser.getRole() == MerchantUserRole.OWNER) {
            long ownerCount = merchantUserRepository.countByMerchantIdAndRole(merchantId, MerchantUserRole.OWNER);
            if (ownerCount <= 1) {
                throw MerchantException.lastOwnerRemoval();
            }
        }

        merchantUserRepository.deleteByMerchantIdAndUserId(merchantId, userId);
        log.info("User {} removed from merchant {}", userId, merchantId);
    }
}
