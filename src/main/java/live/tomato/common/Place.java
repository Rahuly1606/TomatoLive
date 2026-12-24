package live.tomato.common;

import jakarta.validation.constraints.*;

public record Place(
    @NotBlank @Size(max=500) String address,
    @NotNull @DecimalMin("-85") @DecimalMax("85") Double latitude,
    @NotNull @DecimalMin("-180") @DecimalMax("180") Double longitude
) {}
