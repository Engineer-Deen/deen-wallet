package com.glr.deenwallet.recipient;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Saved recipients of a customer: mobile-money numbers, bank and card withdrawal recipients, and bank accounts.
 * Every change checks that the recipient belongs to the calling customer.
 */
@Service
@RequiredArgsConstructor
public class SavedRecipientService {

    private final SavedRecipientRepository savedRecipientRepository;

    /** Recipients of one service. No purpose means Send Money (and saved bank accounts). */
    public List<SavedRecipient> listForUser(UUID userId, String purpose) {
        String p = normalizePurpose(purpose);
        return p == null
                ? savedRecipientRepository.findByUserIdAndPurposeIsNullOrderByCreatedAtDesc(userId)
                : savedRecipientRepository.findByUserIdAndPurposeOrderByCreatedAtDesc(userId, p);
    }

    private static String normalizePurpose(String purpose) {
        if (purpose == null || purpose.isBlank()) return null;
        String p = purpose.trim();
        if (!p.equals("BANK_WITHDRAW") && !p.equals("CARD_WITHDRAW") && !p.equals("WALLET_PAY")) {
            throw new IllegalArgumentException("Invalid recipient type");
        }
        return p;
    }

    public SavedRecipient save(UUID userId, SaveRecipientRequest request) {
        String purpose = normalizePurpose(request.getPurpose());
        boolean alreadySaved = purpose == null
                ? savedRecipientRepository.existsByUserIdAndPhoneNumberAndProviderIdAndPurposeIsNull(
                        userId, request.getPhoneNumber(), request.getProviderId())
                : savedRecipientRepository.existsByUserIdAndPhoneNumberAndProviderIdAndPurpose(
                        userId, request.getPhoneNumber(), request.getProviderId(), purpose);

        if (alreadySaved) {
            throw new IllegalArgumentException("This recipient is already saved");
        }

        SavedRecipient recipient = SavedRecipient.builder()
                .userId(userId)
                .phoneNumber(request.getPhoneNumber())
                .providerId(request.getProviderId())
                .holderName(request.getHolderName())
                .label(request.getLabel())
                .purpose(purpose)
                .build();

        return savedRecipientRepository.save(recipient);
    }


    public SavedRecipient saveBank(UUID userId, SaveBankRecipientRequest request, String bankName, String holderName) {
        // Each service keeps its own saved accounts: the DeenWallet wallet list does not share with Send Money.
        String purpose = normalizePurpose(request.getPurpose());
        boolean alreadySaved = purpose == null
                ? savedRecipientRepository.existsByUserIdAndBankProviderIdAndBankAccountNumberAndPurposeIsNull(
                        userId, request.getBankProviderId(), request.getBankAccountNumber())
                : savedRecipientRepository.existsByUserIdAndBankProviderIdAndBankAccountNumberAndPurpose(
                        userId, request.getBankProviderId(), request.getBankAccountNumber(), purpose);

        if (alreadySaved) {
            throw new IllegalArgumentException("This bank recipient is already saved");
        }

        SavedRecipient recipient = SavedRecipient.builder()
                .userId(userId)
                .recipientType(SavedRecipientType.BANK)
                .bankProviderId(request.getBankProviderId())
                .bankName(bankName)
                .bankAccountNumber(request.getBankAccountNumber())
                .bankHolderName(holderName)
                .bankKycVerified(true)
                .label(request.getLabel())
                .purpose(purpose)
                .build();

        return savedRecipientRepository.save(recipient);
    }

    /**
     * Updates a recipient. The label is always replaced with the value sent.
     * Phone number, provider and holder name change only when a phone number is sent,
     * for example to correct a mistake or when the provider changes.
     */
    @Transactional
    public SavedRecipient update(UUID userId, UUID recipientId, UpdateRecipientRequest request) {
        SavedRecipient recipient = savedRecipientRepository.findById(recipientId)
                .orElseThrow(() -> new IllegalArgumentException("Recipient not found"));

        if (!recipient.getUserId().equals(userId)) {
            throw new IllegalArgumentException("You do not have access to this recipient");
        }

        // The label is replaced even when it is null or empty, so a customer can clear it.
        recipient.setLabel(request.getLabel());

        if (request.getPhoneNumber() != null && !request.getPhoneNumber().isEmpty()) {
            // Refuse the change if another recipient of the same service already has this number and provider.
            String purpose = recipient.getPurpose();
            Optional<SavedRecipient> existing = purpose == null
                    ? savedRecipientRepository.findByUserIdAndPhoneNumberAndProviderIdAndPurposeIsNull(
                            userId, request.getPhoneNumber(), request.getProviderId())
                    : savedRecipientRepository.findByUserIdAndPhoneNumberAndProviderIdAndPurpose(
                            userId, request.getPhoneNumber(), request.getProviderId(), purpose);
            if (existing.isPresent() && !existing.get().getId().equals(recipient.getId())) {
                throw new IllegalArgumentException("This phone number is already saved for another recipient");
            }

            recipient.setPhoneNumber(request.getPhoneNumber());

            if (request.getProviderId() != null && !request.getProviderId().isEmpty()) {
                recipient.setProviderId(request.getProviderId());
            }

            if (request.getHolderName() != null) {
                recipient.setHolderName(request.getHolderName());
            }
        }

        return savedRecipientRepository.save(recipient);
    }

    /**
     * Deletes a recipient. A recipient that already has transactions cannot be deleted,
     * so that transaction history keeps pointing to a real record.
     */
    @Transactional
    public void delete(UUID userId, UUID recipientId) {
        SavedRecipient recipient = savedRecipientRepository.findById(recipientId)
                .orElseThrow(() -> new IllegalArgumentException("Recipient not found"));

        if (!recipient.getUserId().equals(userId)) {
            throw new IllegalArgumentException("You do not have access to this recipient");
        }

        boolean hasTransactions = savedRecipientRepository.hasTransactions(recipientId);

        if (hasTransactions) {
            throw new IllegalStateException(
                    "Cannot delete this recipient because it has transaction history. " +
                            "You can hide it from the list instead, or contact support for assistance."
            );
        }

        savedRecipientRepository.delete(recipient);
    }
}
