package kr.co.aim.api.service;

import kr.co.aim.common.enums.DataType;
import kr.co.aim.common.enums.PurgeLogStatus;
import kr.co.aim.common.enums.SqlOperator;
import kr.co.aim.common.enums.YNState;
import kr.co.aim.domain.command.PurgeLogCreateCommand;
import kr.co.aim.domain.model.PurgeConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class PurgeService {

    private static final int DEFAULT_MAX_LOOP = 100;
    private static final int DEFAULT_BATCH_SIZE = 100;
    private static final long DEFAULT_DELAY_MS = 100L;
    private static final int MAX_ERROR_MSG_LENGTH = 1000;
    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("^[a-zA-Z0-9_]+$");

    private final PurgeLogService purgeLogService;
    private final PurgeConfigService purgeConfigService;
    @Qualifier("mssqlJdbcTemplate")
    private final JdbcTemplate mssqlJdbcTemplate;

    public void purge() {
        String batchId = generateBatchId();

        List<PurgeConfig> purgeConfigList = purgeConfigService.findAll();
        if (CollectionUtils.isEmpty(purgeConfigList)) {
            return;
        }

        for (PurgeConfig purgeConfig : purgeConfigList) {
            if (StringUtils.equals(YNState.Y.getValue(), purgeConfig.getIsActive())) {
                try {
                    executePurgeForTable(purgeConfig, batchId);
                } catch (Exception e) {
                    log.error("Failed to purge table: {}", purgeConfig.getTableName(), e);
                    // 개별 테이블 실패가 전체 루프를 멈추지 않도록 예외 처리
                }
            }
        }
    }

    private void executePurgeForTable(PurgeConfig config, String batchId) {
        int totalDeleted = 0;
        int loopCount = 0;
        int maxLoop = (config.getMaxLoopCount() != null && config.getMaxLoopCount() > 0)
                ? config.getMaxLoopCount()
                : DEFAULT_MAX_LOOP;
        int batchSize = (config.getBatchSize() != null && config.getBatchSize() > 0)
                ? config.getBatchSize()
                : DEFAULT_BATCH_SIZE;
        long delayMs = (config.getDelayMs() != null && config.getDelayMs() > 0)
                ? config.getDelayMs()
                : DEFAULT_DELAY_MS;

        LocalDateTime tableStartTime = LocalDateTime.now();

        try {
            // 1. SQL 식별자 검증 (잘못된 설정 및 SQL 인젝션 방지)
            validateIdentifier("dbName", config.getDbName());
            validateIdentifier("schemaName", config.getSchemaName());
            validateIdentifier("tableName", config.getTableName());
            validateIdentifier("targetColumnName", config.getTargetColumnName());

            // 2. 기준값 계산
            Object criteriaValue = calculateCriteriaValue(config);

            // 전체 경로(Full Path) 생성: [DB_NAME].[SCHEMA_NAME].[TABLE_NAME]
            String fullTableName = String.format("[%s].[%s].[%s]",
                    config.getDbName(),
                    config.getSchemaName(),
                    config.getTableName());

            // 3. 쿼리 생성 (MSSQL TOP 활용)
            String operatorSymbol = getOperatorSymbol(config.getOperator());
            String deleteSql = String.format(
                    "DELETE TOP (%d) FROM %s WHERE [%s] %s ?",
                    batchSize, fullTableName, config.getTargetColumnName(), operatorSymbol
            );

            while (loopCount < maxLoop) {
                LocalDateTime batchStartTime = LocalDateTime.now();

                log.info("Purge start for table: {}, Loop: {}/{}, Query: {}, Criteria: {}",
                        config.getTableName(), loopCount + 1, maxLoop, deleteSql, criteriaValue);

                // 4. 삭제 실행
                int deletedInBatch = mssqlJdbcTemplate.update(deleteSql, criteriaValue);

                // 삭제할 데이터가 없으면 로그를 남기지 않고 즉시 종료
                if (deletedInBatch == 0) {
                    log.info("No data to purge for table: {}. Skipping PurgeLog.", config.getTableName());
                    break;
                }

                totalDeleted += deletedInBatch;
                loopCount++;

                // 5. 성공 로그 기록 (PurgeLogService에서 REQUIRES_NEW로 별도 커밋)
                writeLog(config, batchId, batchStartTime, deletedInBatch, PurgeLogStatus.SUCCESS.getValue(), null);

                // 6. 종료 조건
                if (deletedInBatch < batchSize) {
                    break;
                }

                // 7. 지연 시간 (커넥션 반납 후 대기)
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.warn("Purge interrupted for table: {}", config.getTableName());
                    break;
                }
            }

            log.info("Purge finished for table: {}. Total deleted: {} rows, Loops: {}",
                    config.getTableName(), totalDeleted, loopCount);

        } catch (Exception e) {
            // 실패 이력을 PurgeLog에 기록 후 상위(purge)로 전파
            String errorMsg = truncateErrorMessage(e.getMessage());
            writeLog(config, batchId, tableStartTime, 0, PurgeLogStatus.FAIL.getValue(), errorMsg);
            throw e;
        } finally {
            // 성공/실패 여부와 관계없이 마지막 실행 시간 업데이트
            config.setLastRunTime(LocalDateTime.now());
            purgeConfigService.save(config);
        }
    }

    private String generateBatchId() {
        DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS");
        String timestamp = LocalDateTime.now().format(formatter);
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 4).toUpperCase();
        return timestamp + "_" + suffix;
    }

    private void validateIdentifier(String fieldName, String value) {
        if (StringUtils.isBlank(value) || !IDENTIFIER_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "Invalid SQL identifier for " + fieldName + ": " + value
            );
        }
    }

    private Object calculateCriteriaValue(PurgeConfig config) {
        if (StringUtils.equalsIgnoreCase(DataType.DATE.getValue(), config.getDataType())) {
            if (StringUtils.isBlank(config.getCompValue())) {
                throw new IllegalArgumentException(
                        "COMP_VALUE is blank for DATE purge config. table=" + config.getTableName()
                );
            }
            int days = Integer.parseInt(config.getCompValue().trim());
            if (days < 0) {
                throw new IllegalArgumentException(
                        "COMP_VALUE (days) must be >= 0 for table=" + config.getTableName() + ", value=" + days
                );
            }
            return LocalDateTime.now().minusDays(days);
        }
        return config.getCompValue();
    }

    private String getOperatorSymbol(String operator) {
        if (StringUtils.equals(SqlOperator.LT.name(), operator) || StringUtils.equals(SqlOperator.LT.getValue(), operator) ) {
            return SqlOperator.LT.getValue();
        } else if (StringUtils.equals(SqlOperator.LE.name(), operator) || StringUtils.equals(SqlOperator.LE.getValue(), operator)  ) {
            return SqlOperator.LE.getValue();
        } else if (StringUtils.equals(SqlOperator.GT.name(), operator)  || StringUtils.equals(SqlOperator.GT.getValue(), operator) ) {
            return SqlOperator.GT.getValue();
        } else if (StringUtils.equals(SqlOperator.GE.name(), operator)  || StringUtils.equals(SqlOperator.GE.getValue(), operator) ) {
            return SqlOperator.GE.getValue();
        } else if (StringUtils.equals(SqlOperator.EQ.name(), operator)  || StringUtils.equals(SqlOperator.EQ.getValue(), operator) ) {
            return SqlOperator.EQ.getValue();
        }
        throw new IllegalArgumentException("Unsupported SQL operator: " + operator);
    }

    private String truncateErrorMessage(String message) {
        if (message == null) {
            return null;
        }
        if (message.length() > MAX_ERROR_MSG_LENGTH) {
            return message.substring(0, MAX_ERROR_MSG_LENGTH);
        }
        return message;
    }

    private void writeLog(PurgeConfig config, String batchId, LocalDateTime start, int count, String status, String error) {
        PurgeLogCreateCommand command = PurgeLogCreateCommand.builder()
                .purgeConfigId(config.getId())
                .batchId(batchId)
                .tableName(config.getTableName())
                .startDateTime(start)
                .endDateTime(LocalDateTime.now())
                .deleteCount(count)
                .status(status)
                .errorMsg(error)
                .build();
        purgeLogService.writeLog(command);
    }
}