package services;

import com.billetera_virtual.exceptions.domain.InsufficientBalanceException;
import com.billetera_virtual.exceptions.domain.InvalidAmountException;
import com.billetera_virtual.transaction.application.TransactionService;
import com.billetera_virtual.transaction.domain.Transaction;
import com.billetera_virtual.transaction.domain.port.TransactionRepositoryPort;
import com.billetera_virtual.transaction.domain.port.external.AccountExternalPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;

import static org.hibernate.validator.internal.util.Contracts.assertNotNull;
import static org.junit.Assert.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class TransactionServiceTest {

    @Mock
    private TransactionRepositoryPort transactionRepository;

    @Mock
    private AccountExternalPort accountExternal;

    @InjectMocks
    private TransactionService transactionService;

    @Captor
    private ArgumentCaptor<Transaction> transactionCaptor;

    // TESTS PARA EL METODO makeTransaction

    // --- HAPPY PATH ---
    @Test
    void makeTransaction_ShouldSuccess_WhenDataIsValid() {
        // Arrange
        Transaction transactionMock = new Transaction(null, null, null, null, new BigDecimal("50.00"), null, "Transacción de prueba", null, null);
        String idempotencyKey = "123456789";
        Long userId = 1L;
        String destination = "alias";
        Long originAccountId = 1L;
        Long counterpartyAccountId = 2L;

        when(transactionRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.empty());
        when(accountExternal.getAccountIdByUserId(userId)).thenReturn(originAccountId);
        when(accountExternal.getCounterpartyAccountIdByDestination(destination)).thenReturn(counterpartyAccountId);
        when(accountExternal.makeTransaction(originAccountId, counterpartyAccountId, transactionMock.getAmount())).thenReturn(new BigDecimal("20.00"));
        when(transactionRepository.save(any(Transaction.class))).thenAnswer(invocation -> invocation.getArgument(0));

        // Act
        Transaction transactionResult = transactionService.makeTransaction(transactionMock, destination, userId, idempotencyKey);

        // Assert
        assertNotNull(transactionResult, "La transacción resultante no debe ser null");
        assertEquals(originAccountId, transactionResult.getOriginAccountId());
        assertEquals(counterpartyAccountId, transactionResult.getCounterpartyAccountId());
        assertEquals(new BigDecimal("50.00"), transactionResult.getAmount());
        assertEquals(new BigDecimal("20.00"), transactionResult.getResultingBalance());
        assertEquals("Transacción de prueba", transactionResult.getDetails());
        assertEquals(idempotencyKey, transactionResult.getIdempotencyKey());
        assertEquals(Transaction.TransactionType.TRANSFER, transactionResult.getTransactionType());
        assertNotNull(transactionResult.getTimestamp(), "El timestamp debe ser generado");

        verify(transactionRepository, times(1)).findByIdempotencyKey(idempotencyKey);
        verify(accountExternal, times(1)).getAccountIdByUserId(userId);
        verify(accountExternal, times(1)).getCounterpartyAccountIdByDestination(destination);
        verify(accountExternal, times(1)).makeTransaction(originAccountId, counterpartyAccountId, transactionMock.getAmount());
        verify(transactionRepository, times(1)).save(transactionMock);
    }

    // --- EDGE CASE 1: Idempotencia ---
    @Test
    void makeTransaction_ShouldReturnExistingTransaction_WhenIdempotencyKeyAlreadyExists() {
        // Arrange
        String idempotencyKey = "key-123";
        Transaction existingTransaction = new Transaction();
        existingTransaction.setIdempotencyKey(idempotencyKey);
        existingTransaction.setAmount(new BigDecimal("50.00"));

        when(transactionRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.of(existingTransaction));

        // Act
        Transaction result = transactionService.makeTransaction(
                new Transaction(), "aliasDestino", 1L, idempotencyKey
        );

        // Assert
        assertNotNull(result);
        assertEquals(idempotencyKey, result.getIdempotencyKey());

        // Verificamos estricatamente que NO se llamó al sistema externo ni se intentó guardar nada nuevo
        verifyNoInteractions(accountExternal);
        verify(transactionRepository, never()).save(any(Transaction.class));
    }

    // --- EDGE CASE 2: Excepción delegada (Fondos Insuficientes) ---
    @Test
    void makeTransaction_ShouldThrowInsufficientBalanceException_WhenAccountPortFails() {
        // Arrange
        Transaction transactionMock = new Transaction();
        transactionMock.setAmount(new BigDecimal("5000.00")); // Monto alto

        String idempotencyKey = "key-456";
        Long userId = 1L;
        String destination = "aliasDestino";
        Long originAccountId = 10L;
        Long counterpartyAccountId = 20L;

        when(transactionRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.empty());
        when(accountExternal.getAccountIdByUserId(userId)).thenReturn(originAccountId);
        when(accountExternal.getCounterpartyAccountIdByDestination(destination)).thenReturn(counterpartyAccountId);

        // Simulamos que el puerto arroja la excepción de InsufficientBalance
        when(accountExternal.makeTransaction(originAccountId, counterpartyAccountId, transactionMock.getAmount())).thenThrow(new InsufficientBalanceException("Saldo insuficiente en la cuenta."));

        // Act & Assert
        // Verificamos que la excepción burbujee hacia arriba
        assertThrows(
                InsufficientBalanceException.class,
                () -> transactionService.makeTransaction(transactionMock, destination, userId, idempotencyKey),
                "Se esperaba que el método arrojara InsufficientBalanceException"
        );

        // Verificamos que el flujo se cortó y NUNCA se guardó la transacción
        verify(transactionRepository, never()).save(any(Transaction.class));
    }

    // --- EDGE CASE 3: Falla Temprana (Excepción de Monto o Validaciones Previas) ---
    @Test
    void makeTransaction_ShouldThrowInvalidAmountException_WhenAmountIsZeroOrNegative() {
        // Arrange
        Transaction transactionMock = new Transaction();
        transactionMock.setAmount(new BigDecimal("-10.00")); // Monto negativo

        String idempotencyKey = "key-789";
        Long userId = 1L;
        String destination = "aliasDestino";
        Long originAccountId = 10L;
        Long counterpartyAccountId = 20L;

        when(transactionRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.empty());
        when(accountExternal.getAccountIdByUserId(userId)).thenReturn(originAccountId);
        when(accountExternal.getCounterpartyAccountIdByDestination(destination)).thenReturn(counterpartyAccountId);

        // Simulamos la excepción de monto inválido
        when(accountExternal.makeTransaction(originAccountId, counterpartyAccountId, transactionMock.getAmount()))
                .thenThrow(new InvalidAmountException("El monto no puede ser igual o menor a 0"));

        // Act & Assert
        assertThrows(
                InvalidAmountException.class,
                () -> transactionService.makeTransaction(transactionMock, destination, userId, idempotencyKey)
        );

        // La regla de oro en QA: Asegurarnos de que el estado no fue corrompido
        verify(transactionRepository, never()).save(any(Transaction.class));
    }

    // TESTS PARA EL METODO createDeposit

    // --- HAPPY PATH ---
    @Test
    void createDeposit_ShouldSaveTransactionWithCorrectData_WhenInvoked() {
        // Arrange
        Long accountId = 10L;
        BigDecimal amount = new BigDecimal("5000.00");
        BigDecimal resultingBalance = new BigDecimal("15000.00");
        String idempotenceKey = "deposito-mp-123";

        // Act
        transactionService.createDeposit(accountId, amount, resultingBalance, idempotenceKey);

        // Assert
        // 1. Verificamos que el save se llamó 1 sola vez y CAPTURAMOS el objeto que se le pasó
        verify(transactionRepository, times(1)).save(transactionCaptor.capture());

        // 2. Extraemos el objeto capturado
        Transaction savedTransaction = transactionCaptor.getValue();

        // 3. Validamos que el mapeo interno fue perfecto
        assertNotNull(savedTransaction, "La transacción a guardar no debe ser null");
        assertEquals(Transaction.TransactionType.DEPOSIT, savedTransaction.getTransactionType());
        assertEquals(accountId, savedTransaction.getCounterpartyAccountId());
        assertEquals(amount, savedTransaction.getAmount());
        assertEquals(resultingBalance, savedTransaction.getResultingBalance());
        assertEquals("Deposito desde Mercado Pago", savedTransaction.getDetails());
        assertEquals(idempotenceKey, savedTransaction.getIdempotencyKey());
        assertNotNull(savedTransaction.getTimestamp(), "El sistema debió generar un timestamp");
    }

    // --- EDGE CASE 1 : Clave de idempotencia repetida ---
    @Test
    void createDeposit_ShouldNotSaveTransaction_WhenIdempotencyKeyAlreadyExists() {
        // Arrange
        Long accountId = 10L;
        BigDecimal amount = new BigDecimal("5000.00");
        BigDecimal resultingBalance = new BigDecimal("15000.00");
        String idempotenceKey = "deposito-mp-123";

        // Simulamos que la base de datos ya tiene una transacción con esta llave
        Transaction existingTransaction = new Transaction();
        existingTransaction.setIdempotencyKey(idempotenceKey);

        when(transactionRepository.findByIdempotencyKey(idempotenceKey))
                .thenReturn(Optional.of(existingTransaction));

        // Act
        transactionService.createDeposit(accountId, amount, resultingBalance, idempotenceKey);

        // Assert
        verify(transactionRepository, times(1)).findByIdempotencyKey(idempotenceKey);

        verify(transactionRepository, never()).save(any(Transaction.class));
    }

}
