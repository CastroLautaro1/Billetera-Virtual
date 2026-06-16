package services;

import com.billetera_virtual.exceptions.domain.AccessDeniedException;
import com.billetera_virtual.exceptions.domain.EntityNotFoundException;
import com.billetera_virtual.exceptions.domain.InsufficientBalanceException;
import com.billetera_virtual.exceptions.domain.InvalidAmountException;
import com.billetera_virtual.transaction.application.TransactionService;
import com.billetera_virtual.transaction.domain.Transaction;
import com.billetera_virtual.transaction.domain.dto.TransactionAccountInfo;
import com.billetera_virtual.transaction.domain.dto.TransactionReceiptInfo;
import com.billetera_virtual.transaction.domain.port.TransactionRepositoryPort;
import com.billetera_virtual.transaction.domain.port.external.AccountExternalPort;
import com.billetera_virtual.transaction.domain.port.external.ReceiptGeneratorPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.hibernate.validator.internal.util.Contracts.assertNotNull;
import static org.junit.Assert.assertEquals;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
public class TransactionServiceTest {

    @Mock
    private TransactionRepositoryPort transactionRepository;

    @Mock
    private AccountExternalPort accountExternal;

    @Mock
    private ReceiptGeneratorPort receiptGenerator;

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

    // TESTS PARA EL METODO generateReceipt

    // --- HAPPY PATH ---
    @Test
    void generateReceipt_ShouldReturnPdfBytes_WhenAllDataIsValid() {
        // Arrange
        Long txId = 1L;
        Transaction txMock = new Transaction();
        txMock.setOriginAccountId(10L);
        txMock.setCounterpartyAccountId(20L);

        TransactionAccountInfo originInfo = mock(TransactionAccountInfo.class);
        TransactionAccountInfo destInfo = mock(TransactionAccountInfo.class);
        byte[] expectedPdfBytes = new byte[]{1, 2, 3};

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));
        when(accountExternal.getAccountReceipt(txMock.getOriginAccountId())).thenReturn(originInfo);
        when(accountExternal.getAccountReceipt(txMock.getCounterpartyAccountId())).thenReturn(destInfo);
        when(receiptGenerator.generateReceipt(txMock, originInfo, destInfo)).thenReturn(expectedPdfBytes);

        // Act
        byte[] actualBytes = transactionService.generateReceipt(txId);

        // Assert
        assertArrayEquals(expectedPdfBytes, actualBytes, "Los bytes del recibo deben coincidir");
    }

    // --- EDGE CASE 1: No encuentra la Transacción ---
    @Test
    void generateReceipt_ShouldThrowException_WhenTransactionNotFound() {
        // Arrange
        Long txId = 99L;
        when(transactionRepository.getById(txId)).thenReturn(Optional.empty());

        // Act & Assert
        EntityNotFoundException exception = assertThrows(
                EntityNotFoundException.class,
                () -> transactionService.generateReceipt(txId),
                "Debe fallar si la transacción no existe"
        );
        assertEquals("Transaccion no encontrada", exception.getMessage());

        // Verificaciones vitales de aislamiento
        verifyNoInteractions(accountExternal);
        verifyNoInteractions(receiptGenerator);
    }

    // --- EDGE CASE 2: Falla la Cuenta de Origen ---
    @Test
    void generateReceipt_ShouldThrowException_WhenOriginAccountNotFound() {
        // Arrange
        Long txId = 1L;
        Transaction txMock = new Transaction();
        txMock.setOriginAccountId(10L);
        // ... (resto del setup)

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));
        when(accountExternal.getAccountReceipt(txMock.getOriginAccountId()))
                .thenThrow(new EntityNotFoundException("Cuenta origen no encontrada"));

        // Act & Assert
        assertThrows(
                EntityNotFoundException.class,
                () -> transactionService.generateReceipt(txId),
                "Debe fallar si la cuenta de origen no existe"
        );

        // Verificamos que NO intentó buscar la de destino ni generar el recibo
        verify(accountExternal, times(1)).getAccountReceipt(txMock.getOriginAccountId());
        verifyNoMoreInteractions(accountExternal);
        verifyNoInteractions(receiptGenerator);
    }

    // --- EDGE CASE 3: Falla la Cuenta de Destino ---
    @Test
    void generateReceipt_ShouldThrowException_WhenDestAccountNotFound() {
        // Arrange
        Long txId = 1L;
        Transaction txMock = new Transaction();
        txMock.setOriginAccountId(10L);
        txMock.setCounterpartyAccountId(20L);
        TransactionAccountInfo originInfo = mock(TransactionAccountInfo.class);

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));
        // La de origen SI existe
        when(accountExternal.getAccountReceipt(txMock.getOriginAccountId())).thenReturn(originInfo);
        // La de destino falla
        when(accountExternal.getAccountReceipt(txMock.getCounterpartyAccountId()))
                .thenThrow(new EntityNotFoundException("Cuenta destino no encontrada"));

        // Act & Assert
        assertThrows(
                EntityNotFoundException.class,
                () -> transactionService.generateReceipt(txId),
                "Debe fallar si la cuenta de destino no existe"
        );

        // El recibo no deberia generarse
        verifyNoInteractions(receiptGenerator);
    }

    // TESTS PARA EL METODO getById

    // --- HAPPY PATH 1 : El usuario es ADMIN ---
    @Test
    void getById_ShouldReturnTransaction_WhenRoleIsAdmin() {
        // Arrange
        Long txId = 1L;
        Long adminAccountId = 99L; // No coincide con la transacción
        Transaction txMock = new Transaction();
        txMock.setOriginAccountId(10L);
        txMock.setCounterpartyAccountId(20L);

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));

        // Act
        Transaction result = transactionService.getById(txId, adminAccountId, "ADMIN");

        // Assert
        assertNotNull(result);
        verify(transactionRepository, times(1)).getById(txId);
    }

    // --- HAPPY PATH 2 : Usuario de origen ---
    @Test
    void getById_ShouldReturnTransaction_WhenUserIsOrigin() {
        // Arrange
        Long txId = 1L;
        Long userAccountId = 10L;
        Transaction txMock = new Transaction();
        txMock.setOriginAccountId(userAccountId); // Coincide con el usuario
        txMock.setCounterpartyAccountId(20L);

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));

        // Act
        Transaction result = transactionService.getById(txId, userAccountId, "USER");

        // Assert
        assertNotNull(result);
        assertEquals(userAccountId, result.getOriginAccountId());
    }

    // --- HAPPY PATH 3 : Usuario de destino ---
    @Test
    void getById_ShouldReturnTransaction_WhenUserIsCounterparty() {
        // Arrange
        Long txId = 1L;
        Long userAccountId = 20L;
        Transaction txMock = new Transaction();
        txMock.setOriginAccountId(10L);
        txMock.setCounterpartyAccountId(userAccountId); // Coincide con el usuario

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));

        // Act
        Transaction result = transactionService.getById(txId, userAccountId, "USER");

        // Assert
        assertNotNull(result);
        assertEquals(userAccountId, result.getCounterpartyAccountId());
    }

    // --- EDGE CASE 1 : La transacción no existe
    @Test
    void getById_ShouldThrowEntityNotFoundException_WhenTransactionDoesNotExist() {
        // Arrange
        Long txId = 99L;
        when(transactionRepository.getById(txId)).thenReturn(Optional.empty());

        // Act & Assert
        assertThrows(
                EntityNotFoundException.class,
                () -> transactionService.getById(txId, 10L, "USER"),
                "Debe fallar rápido si la base de datos no encuentra el ID"
        );
    }

    // --- EDGE CASE 2 : Acceso denegado, la transacción no pertecene al usuario
    @Test
    void getById_ShouldThrowAccessDeniedException_WhenUserIsNotOwnerNorAdmin() {
        // Arrange
        Long txId = 1L;
        Long hackerAccountId = 50L; // No tiene nada que ver con la tx
        Transaction txMock = new Transaction();
        txMock.setOriginAccountId(10L);
        txMock.setCounterpartyAccountId(20L);

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));

        // Act & Assert
        AccessDeniedException exception = assertThrows(
                AccessDeniedException.class,
                () -> transactionService.getById(txId, hackerAccountId, "USER"),
                "Debe denegar el acceso a usuarios ajenos a la transacción"
        );

        assertEquals("La transaccion no pertenece al usuario.", exception.getMessage());
    }

    // TESTS PARA EL METODO getTransactionReceipt

    // --- HAPPY PATH 1 : La transacción es una transferencia
    @Test
    void getTransactionReceipt_ShouldReturnData_WhenTypeIsTransfer() {
        // Arrange
        Long txId = 1L;
        Long userId = 10L;

        Transaction txMock = new Transaction();
        txMock.setId(txId);
        txMock.setTransactionType(Transaction.TransactionType.TRANSFER);
        txMock.setOriginAccountId(userId); // Para engañar la validación interna de getById
        txMock.setCounterpartyAccountId(20L);
        txMock.setAmount(new BigDecimal("100.00"));
        txMock.setResultingBalance(new BigDecimal("500.00"));
        txMock.setDetails("Transferencia normal");
        txMock.setTimestamp(OffsetDateTime.now());

        TransactionAccountInfo originInfo = new TransactionAccountInfo("Juan Origen", "111", "alias1");
        TransactionAccountInfo destInfo = new TransactionAccountInfo("Maria Destino", "222", "alias2");

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));
        when(accountExternal.getAccountReceipt(txMock.getOriginAccountId())).thenReturn(originInfo);
        when(accountExternal.getAccountReceipt(txMock.getCounterpartyAccountId())).thenReturn(destInfo);

        // Act
        TransactionReceiptInfo result = transactionService.getTransactionReceipt(txId, userId, "USER");

        // Assert
        assertNotNull(result);
        assertEquals("Juan Origen", result.originFullname());
        assertEquals("Maria Destino", result.destinationFullname());

        verify(accountExternal, times(2)).getAccountReceipt(anyLong());
    }

    // --- HAPPY PATH 2 : La transacción es un deposito
    @Test
    void getTransactionReceipt_ShouldReturnDataWithMercadoPago_WhenTypeIsDeposit() {
        // Arrange
        Long txId = 1L;
        Long adminId = 99L; // ADMIN para bypasear la validación de getById facilmente

        Transaction txMock = new Transaction();
        txMock.setTransactionType(Transaction.TransactionType.DEPOSIT); // Tipo Deposito
        txMock.setCounterpartyAccountId(20L);

        TransactionAccountInfo destInfo = new TransactionAccountInfo("Maria Destino", "222", "alias2");

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));
        when(accountExternal.getAccountReceipt(txMock.getCounterpartyAccountId())).thenReturn(destInfo);

        // Act
        TransactionReceiptInfo result = transactionService.getTransactionReceipt(txId, adminId, "ADMIN");

        // Assert
        assertNotNull(result);
        assertEquals("Mercado Pago", result.originFullname());
        assertEquals("-", result.originCvu());

        // El puerto externo se debe haber llamado una sola vez, para la cuenta de destinto
        verify(accountExternal, times(1)).getAccountReceipt(anyLong());
    }

    // --- EDGE CASE 1 : No se encuentra la cuenta de origen
    @Test
    void getTransactionReceipt_ShouldThrowException_WhenOriginAccountNotFound() {
        Long txId = 1L;
        Long userId = 10L;
        Transaction txMock = new Transaction();
        txMock.setTransactionType(Transaction.TransactionType.TRANSFER);
        txMock.setOriginAccountId(userId);

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));
        when(accountExternal.getAccountReceipt(userId))
                .thenThrow(new EntityNotFoundException("Origen no existe"));

        assertThrows(
                EntityNotFoundException.class,
                () -> transactionService.getTransactionReceipt(txId, userId, "USER"),
                "Debe fallar si la cuenta de origen no existe");
    }

    // --- EDGE CASE 2 : No se encuentra la cuenta de destino
    @Test
    void getTransactionReceipt_ShouldThrowException_WhenDestAccountNotFound() {
        Long txId = 1L;
        Transaction txMock = new Transaction();
        txMock.setTransactionType(Transaction.TransactionType.DEPOSIT); // Prueba con deposito para variar
        txMock.setCounterpartyAccountId(20L);

        when(transactionRepository.getById(txId)).thenReturn(Optional.of(txMock));
        when(accountExternal.getAccountReceipt(txMock.getCounterpartyAccountId()))
                .thenThrow(new EntityNotFoundException("Destino no existe"));

        assertThrows(
                EntityNotFoundException.class,
                () -> transactionService.getTransactionReceipt(txId, 99L, "ADMIN"),
                "Debe fallar si la cuenta de destino no existe");
    }

    // --- EDGE CASE 3 : Falla temprana en caso de que getById arroje una excepción
    @Test
    void getTransactionReceipt_ShouldBubbleUpException_WhenGetByIdFails() {
        Long txId = 99L;
        when(transactionRepository.getById(txId)).thenReturn(Optional.empty());

        assertThrows(EntityNotFoundException.class,
                () -> transactionService.getTransactionReceipt(txId, 10L, "USER"),
                "Debe fallar si la transacción no existe");

        // Como fallo no deberia seguir ejecutando codigo
        verifyNoInteractions(accountExternal);
    }

    // TESTS PARA EL METODO getHistory
    // Variables Dummy para llenar los parámetros que no importan en este test
    private final Long dummyAccountId = 1L;
    private final Pageable dummyPageable = PageRequest.of(0, 10);
    private final Page<Transaction> dummyPage = new PageImpl<>(Collections.emptyList());

    // --- HAPPY PATH 1 : El nombre tiene espacios extras ---
    @Test
    void getHistory_ShouldTrimName_WhenNameHasExtraSpaces() {
        // Arrange
        String dirtyName = "   Juan Carlos   ";
        String expectedCleanName = "Juan Carlos";

        when(transactionRepository.findAllWithFilters(
                eq(dummyAccountId), any(), any(), any(), any(), any(), eq(expectedCleanName), eq(dummyPageable)
        )).thenReturn(dummyPage);

        // Act
        Page<Transaction> result = transactionService.getHistory(
                dummyAccountId, null, null, null, null, null, dirtyName, dummyPageable
        );

        // Assert
        assertNotNull(result);

        // Verificar que el repositorio recibio el String limpio
        verify(transactionRepository, times(1)).findAllWithFilters(
                eq(dummyAccountId), any(), any(), any(), any(), any(), eq(expectedCleanName), eq(dummyPageable)
        );
    }

    // --- HAPPY PATH 2 : El nombre es nulo ---
    @Test
    void getHistory_ShouldPassNull_WhenNameIsNull() {
        // Arrange
        String nullName = null;

        when(transactionRepository.findAllWithFilters(
                eq(dummyAccountId), any(), any(), any(), any(), any(), isNull(), eq(dummyPageable)
        )).thenReturn(dummyPage);

        // Act
        transactionService.getHistory(
                dummyAccountId, null, null, null, null, null, nullName, dummyPageable
        );

        // Assert
        verify(transactionRepository, times(1)).findAllWithFilters(
                eq(dummyAccountId), any(), any(), any(), any(), any(), isNull(), eq(dummyPageable)
        );
    }

    // --- HAPPY PATH 3 : El nombre solo contiene espacios ---
    @Test
    void getHistory_ShouldPassNull_WhenNameIsBlank() {
        // Arrange
        String blankName = "      ";

        when(transactionRepository.findAllWithFilters(
                eq(dummyAccountId), any(), any(), any(), any(), any(), isNull(), eq(dummyPageable)
        )).thenReturn(dummyPage);

        // Act
        transactionService.getHistory(
                dummyAccountId, null, null, null, null, null, blankName, dummyPageable
        );

        // Assert
        verify(transactionRepository, times(1)).findAllWithFilters(
                eq(dummyAccountId), any(), any(), any(), any(), any(), isNull(), eq(dummyPageable)
        );
    }

    // --- HAPPY PATH 4 : Comparar lo que devuelve el metodo ---
    @Test
    void getHistory_ShouldReturnTransactionPage_WhenDataIsValid() {
        // Arrange
        Long accountId = 1L;
        Transaction.TransactionType type = Transaction.TransactionType.TRANSFER;
        Double minAmount = 10.00;
        Double maxAmount = 500.00;
        OffsetDateTime start = OffsetDateTime.now().minusDays(7);
        OffsetDateTime end = OffsetDateTime.now();
        String name = "Juan";
        Pageable pageable = PageRequest.of(0, 10);

        Transaction tx1 = new Transaction();
        Transaction tx2 = new Transaction();
        Page<Transaction> expectedPage = new PageImpl<>(List.of(tx1, tx2));

        when(transactionRepository.findAllWithFilters(
                accountId, type, minAmount, maxAmount, start, end, name, pageable
        )).thenReturn(expectedPage);

        // Act
        Page<Transaction> result = transactionService.getHistory(
                accountId, type, minAmount, maxAmount, start, end, name, pageable
        );

        // Assert
        assertNotNull(result, "El resultado devuelto no debería ser nulo");
        assertEquals(2, result.getContent().size());

        // Validar que el servicio retorna literalmente la misma instancia
        assertSame(
                expectedPage,
                result,
                "El servicio debe retornar exactamente la misma instancia Page entregada por el repositorio"
        );

        // Verificamos que los parametros pasaron intactos al repo
        verify(transactionRepository, times(1)).findAllWithFilters(
                accountId, type, minAmount, maxAmount, start, end, name, pageable
        );
    }

    // TESTS PARA EL METODO getAllTransactions

    // --- HAPPY PATH 1 ---
    @Test
    void getAllTransactions_ShouldReturnTransactionPage_WhenInvoked() {
        // Arrange
        Pageable pageableMock = PageRequest.of(0, 20);

        Transaction tx1 = new Transaction();
        Transaction tx2 = new Transaction();
        // Instancia original en memoria que Mockito devolverá
        Page<Transaction> expectedPage = new PageImpl<>(List.of(tx1, tx2));

        when(transactionRepository.findAll(pageableMock)).thenReturn(expectedPage);

        // Act
        Page<Transaction> result = transactionService.getAllTransactions(pageableMock);

        // Assert
        assertNotNull(result, "El resultado devuelto no debería ser null");

        // Validamos que el servicio no alteró el objeto devuelto
        assertSame(
                expectedPage,
                result,
                "El servicio debe retornar exactamente la misma instancia Page entregada por el repositorio"
        );

        verify(transactionRepository, times(1)).findAll(pageableMock);
    }

    // TESTS PARA EL METODO getAllByUserId

    // --- HAPPY PATH  ---
    @Test
    void getAllByUserId_ShouldReturnTransactionPage_WhenUserExists() {
        // Arrange
        Long userId = 10L;
        Long expectedAccountId = 55L;
        Pageable pageableMock = PageRequest.of(0, 10);

        Page<Transaction> expectedPage = new PageImpl<>(Collections.emptyList());

        when(accountExternal.getAccountIdByUserId(userId)).thenReturn(expectedAccountId);
        when(transactionRepository.getAllByAccountId(expectedAccountId, pageableMock)).thenReturn(expectedPage);

        // Act
        Page<Transaction> result = transactionService.getAllByUserId(userId, pageableMock);

        // Assert
        assertNotNull(result, "El resultado no debería ser null");

        assertSame(
                expectedPage,
                result,
                "El servicio debe retornar exactamente la misma instancia Page entregada por el repositorio"
        );

        verify(accountExternal, times(1)).getAccountIdByUserId(userId);
        verify(transactionRepository, times(1)).getAllByAccountId(expectedAccountId, pageableMock);
    }

    // --- EDGE CASE 1 : El usuario no existe ---
    @Test
    void getAllByUserId_ShouldThrowException_WhenUserNotFound() {
        // Arrange
        Long userId = 99L;
        Pageable pageableMock = PageRequest.of(0, 10);

        // Simulamos que el puerto falla al buscar al usuario
        when(accountExternal.getAccountIdByUserId(userId)).thenThrow(new EntityNotFoundException("Usuario no encontrado"));

        // Act & Assert
        EntityNotFoundException thrownException = assertThrows(
                EntityNotFoundException.class,
                () -> transactionService.getAllByUserId(userId, pageableMock),
                "Debe arrojar excepción si el puerto externo no encuentra la cuenta"
        );

        assertEquals("Usuario no encontrado", thrownException.getMessage());

        // Validar que nunca se llamo al metodo getAllByAccountId
        verify(accountExternal, times(1)).getAccountIdByUserId(userId);
        verify(transactionRepository, never()).getAllByAccountId(anyLong(), any(Pageable.class));
    }

    // TESTS PARA EL METODO existsByIdempotenceKey

    // --- HAPPY PATH 1 : Retorna true
    @Test
    void existsByIdempotenceKey_ShouldReturnTrue_WhenKeyExists() {
        // Arrange
        String idempotenceKey = "existing-key-123";
        when(transactionRepository.existsByIdempotenceKey(idempotenceKey)).thenReturn(true);

        // Act
        boolean result = transactionService.existsByIdempotenceKey(idempotenceKey);

        // Assert
        assertTrue(result, "El servicio debe retornar true si la llave existe en la BD");
        verify(transactionRepository, times(1)).existsByIdempotenceKey(idempotenceKey);
    }

    // --- HAPPY PATH 1 : Retorna false
    @Test
    void existsByIdempotenceKey_ShouldReturnFalse_WhenKeyDoesNotExist() {
        // Arrange
        String idempotenceKey = "new-key-456";
        when(transactionRepository.existsByIdempotenceKey(idempotenceKey)).thenReturn(false);

        // Act
        boolean result = transactionService.existsByIdempotenceKey(idempotenceKey);

        // Assert
        assertFalse(result, "El servicio debe retornar false si la llave no existe en la BD");
        verify(transactionRepository, times(1)).existsByIdempotenceKey(idempotenceKey);
    }


}
