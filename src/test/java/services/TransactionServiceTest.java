package services;

import com.billetera_virtual.transaction.application.TransactionService;
import com.billetera_virtual.transaction.domain.port.TransactionRepositoryPort;
import com.billetera_virtual.transaction.domain.port.external.AccountExternalPort;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class TransactionServiceTest {

    @Mock
    TransactionRepositoryPort transactionRepository;

    @Mock
    AccountExternalPort accountExternalPort;

    @InjectMocks
    TransactionService transactionService;

}
