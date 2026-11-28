#ifndef LUME_MLIR_CAPI_H
#define LUME_MLIR_CAPI_H

/*
 * Lume 使用的 MLIR 23 C ABI 子集。
 * Kotlin/JVM 走 Panama 自己声明签名；Kotlin/Native 通过这个头让 cinterop 生成绑定。
 * 类型布局必须与 MLIR 的 mlir-c/IR.h / ExecutionEngine.h 一致。
 */

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    const char *data;
    size_t length;
} MlirStringRef;

typedef struct {
    int64_t value;
} MlirLogicalResult;

typedef void (*MlirStringCallback)(MlirStringRef, void *);

typedef struct MlirContextImpl *MlirContext;
typedef struct MlirDialectRegistryImpl *MlirDialectRegistry;
typedef struct MlirModuleImpl *MlirModule;
typedef struct MlirOperationImpl *MlirOperation;
typedef struct MlirPassManagerImpl *MlirPassManager;
typedef struct MlirOpPassManagerImpl *MlirOpPassManager;
typedef struct MlirExecutionEngineImpl *MlirExecutionEngine;

MlirContext mlirContextCreate(void);
void mlirContextDestroy(MlirContext context);
MlirDialectRegistry mlirDialectRegistryCreate(void);
void mlirDialectRegistryDestroy(MlirDialectRegistry registry);
void mlirRegisterAllDialects(MlirDialectRegistry registry);
void mlirContextAppendDialectRegistry(MlirContext context, MlirDialectRegistry registry);
void mlirRegisterAllPasses(void);
void mlirRegisterAllLLVMTranslations(MlirContext context);

MlirModule mlirModuleCreateParse(MlirContext context, MlirStringRef module);
MlirOperation mlirModuleGetOperation(MlirModule module);
void mlirModuleDestroy(MlirModule module);
bool mlirOperationVerify(MlirOperation operation);
void mlirOperationPrint(MlirOperation operation, MlirStringCallback callback, void *userData);

MlirPassManager mlirPassManagerCreate(MlirContext context);
void mlirPassManagerDestroy(MlirPassManager passManager);
MlirOpPassManager mlirPassManagerGetAsOpPassManager(MlirPassManager passManager);
MlirLogicalResult mlirOpPassManagerAddPipeline(
    MlirOpPassManager opPassManager, MlirStringRef pipeline,
    MlirStringCallback callback, void *userData);
MlirLogicalResult mlirPassManagerRunOnOp(MlirPassManager passManager, MlirOperation operation);

char *mlirTranslateModuleToLLVMIRToString(MlirOperation operation);

MlirExecutionEngine mlirExecutionEngineCreate(
    MlirModule module, int optLevel, int numPaths, const char **paths,
    bool enableObjectDump, bool enableJitDebug);
void mlirExecutionEngineDestroy(MlirExecutionEngine engine);
void *mlirExecutionEngineLookup(MlirExecutionEngine engine, MlirStringRef symbol);

void free(void *ptr);

#ifdef __cplusplus
}
#endif

#endif
