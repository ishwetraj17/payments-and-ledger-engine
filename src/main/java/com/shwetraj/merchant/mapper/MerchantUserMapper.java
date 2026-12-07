package com.shwetraj.merchant.mapper;

import com.shwetraj.merchant.dto.MerchantUserResponseDTO;
import com.shwetraj.merchant.entity.MerchantUser;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

/**
 * MapStruct mapper for {@link MerchantUser} → {@link MerchantUserResponseDTO}.
 */
@Mapper
public interface MerchantUserMapper {

    @Mapping(target = "merchantId", source = "merchant.id")
    @Mapping(target = "userId",     source = "user.id")
    @Mapping(target = "userEmail",  source = "user.email")
    @Mapping(target = "userName",   source = "user.name")
    MerchantUserResponseDTO toResponseDTO(MerchantUser merchantUser);
}
