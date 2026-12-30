parser grammar SqlServerParser;

options { tokenVocab = SqlServerLineageLexer; }

singleStatement
    : statement SEMI? EOF
    ;

statement
    : query                                                          #statementDefault
    | insertStatement                                                #insertStmt
    | bulkInsertStatement                                            #bulkInsertStmt
    | updateStatisticsStatement                                      #updateStatisticsStmt
    | updateStatement                                                #updateStmt
    | deleteStatement                                                #deleteStmt
    | mergeStatement                                                 #mergeStmt
    | createStatisticsStatement                                      #createStatisticsStmt
    | createIndexStatement                                           #createIndexStmt
    | alterIndexStatement                                            #alterIndexStmt
    | dropStatisticsStatement                                        #dropStatisticsStmt
    | dropIndexStatement                                             #dropIndexStmt
    | databaseStatement                                              #databaseStmt
    | principalStatement                                             #principalStmt
    | createSchemaStatement                                          #createSchemaStmt
    | alterSchemaStatement                                           #alterSchemaStmt
    | typeStatement                                                  #typeStmt
    | sequenceStatement                                              #sequenceStmt
    | securityObjectStatement                                        #securityObjectStmt
    | securityPolicyStatement                                        #securityPolicyStmt
    | createSynonymStatement                                         #createSynonymStmt
    | externalObjectStatement                                        #externalObjectStmt
    | createProcedureStatement                                       #createProcedureStmt
    | createFunctionStatement                                        #createFunctionStmt
    | createTriggerStatement                                         #createTriggerStmt
    | createTableStatement                                           #createTableStmt
    | declareTableVariableStatement                                  #declareTableVariableStmt
    | declareScalarVariableStatement                                 #declareScalarVariableStmt
    | createViewStatement                                            #createViewStmt
    | alterViewStatement                                             #alterViewStmt
    | dropSchemaStatement                                            #dropSchemaStmt
    | dropSynonymStatement                                           #dropSynonymStmt
    | dropProcedureStatement                                         #dropProcedureStmt
    | dropFunctionStatement                                          #dropFunctionStmt
    | dropTriggerStatement                                           #dropTriggerStmt
    | dropTableStatement                                             #dropTableStmt
    | dropViewStatement                                              #dropViewStmt
    | truncateTableStatement                                         #truncateTableStmt
    | alterTableStatement                                            #alterTableStmt
    | alterFunctionStatement                                         #alterFunctionStmt
    | alterProcedureStatement                                        #alterProcedureStmt
    | useStatement                                                   #useStmt
    | setStatement                                                   #setStmt
    | executeStatement                                               #executeStmt
    | transactionStatement                                           #transactionStmt
    | backupRestoreStatement                                         #backupRestoreStmt
    | dbccStatement                                                  #dbccStmt
    | externalModelStatement                                         #externalModelStmt
    | scriptControlStatement                                         #scriptControlStmt
    | grantStatement                                                 #grantStmt
    | revokeStatement                                                #revokeStmt
    | denyStatement                                                  #denyStmt
    | showStatement                                                  #showStmt
    | describeStatement                                              #describeStmt
    | commentStatement                                               #commentStmt
    ;

// ============ Query ============

query
    : ctes? queryTerm queryOrganization
    ;

ctes
    : WITH (xmlNamespaces (COMMA namedQuery (COMMA namedQuery)*)?
           | namedQuery (COMMA namedQuery)*)
    ;

xmlNamespaces
    : XMLNAMESPACES LPAREN xmlNamespace (COMMA xmlNamespace)* RPAREN
    ;

xmlNamespace
    : string AS identifier
    | DEFAULT string
    ;

namedQuery
    : name=identifier (LPAREN columnAliases=identifierList RPAREN)? AS LPAREN query RPAREN
    ;

queryTerm
    : queryPrimary                                                   #queryTermDefault
    | left=queryTerm INTERSECT setQuantifier? right=queryTerm        #setOperation
    | left=queryTerm (UNION | EXCEPT) setQuantifier? right=queryTerm #setOperation
    ;

queryPrimary
    : querySpecification                                             #queryPrimaryDefault
    | LPAREN query RPAREN                                            #subqueryPrimary
    ;

querySpecification
    : selectClause selectIntoClause? fromClause? whereClause? groupByClause? havingClause?
    ;

selectClause
    : SELECT setQuantifier? topClause? selectItemList
    ;

selectIntoClause
    : INTO multipartIdentifier
    ;

queryHintClause
    : OPTION LPAREN queryHintItem (COMMA queryHintItem)* RPAREN
    ;

queryHintItem
    : RECOMPILE
    | MAXDOP number
    | OPTIMIZE FOR LPAREN queryHintContent* RPAREN
    | identifier queryHintContent*
    ;

queryHintContent
    : LPAREN queryHintContent* RPAREN
    | identifier
    | number
    | string
    | COMMA
    | DOT
    | EQ
    ;

topClause
    : TOP (LPAREN expression RPAREN | NUMBER_LITERAL) PERCENT_KEYWORD? (WITH (TIES | APPROXIMATE))?
    ;

setQuantifier
    : DISTINCT
    | ALL
    ;

selectItemList
    : selectItem (COMMA selectItem)*
    ;

selectItem
    : expression (AS? alias=identifier)?                             #selectExpression
    | qualifiedName DOT STAR                                         #selectQualifiedStar
    | STAR                                                           #selectStar
    ;

fromClause
    : FROM relationList
    ;

relationList
    : relation (COMMA relation)*
    ;

relation
    : relationPrimary tableOperator* joinRelation*
    ;

relationPrimary
    : multipartIdentifier FOR SYSTEM_TIME temporalTablePeriod tableHint? tableAlias tableSampleClause? tableHint? #temporalTableName
    | AI_GENERATE_CHUNKS LPAREN SOURCE EQ textSource=expression COMMA CHUNK_TYPE EQ FIXED
      (COMMA CHUNK_SIZE EQ chunkSize=expression)? (COMMA OVERLAP EQ overlap=expression)?
      (COMMA ENABLE_CHUNK_SET_ID EQ setId=expression)? RPAREN tableAlias
                                                                      #generateChunksRelation
    | VECTOR_SEARCH LPAREN TABLE EQ multipartIdentifier sourceAlias=tableAlias
      COMMA COLUMN EQ identifier COMMA SIMILAR_TO EQ queryVector=expression
      COMMA METRIC EQ string (COMMA TOP_N EQ number)? RPAREN resultAlias=tableAlias
                                                                      #vectorSearchRelation
    | name=(CONTAINSTABLE | FREETEXTTABLE) LPAREN multipartIdentifier COMMA STAR COMMA expressionList RPAREN
      tableAlias                                                      #fullTextWildcardTableFunction
    | multipartIdentifier LPAREN expressionList? RPAREN tableFunctionSchema? tableAlias #tableValuedFunction
    | multipartIdentifier tableHint? tableAlias tableSampleClause? tableHint? #tableName
    | LPAREN VALUES valuesClause (COMMA valuesClause)* RPAREN tableAlias #valuesTable
    | LPAREN query RPAREN tableAlias                                 #aliasedQuery
    | LPAREN relation RPAREN tableAlias                              #aliasedRelation
    ;

tableSampleClause
    : TABLESAMPLE SYSTEM? LPAREN expression (PERCENT_KEYWORD | ROWS)? RPAREN
      (REPEATABLE LPAREN expression RPAREN)?
    ;

temporalTablePeriod
    : AS OF expression
    | FROM expression TO expression
    | BETWEEN expression AND expression
    | CONTAINED IN LPAREN expression COMMA expression RPAREN
    | ALL
    ;

tableFunctionSchema
    : WITH LPAREN tableFunctionColumn (COMMA tableFunctionColumn)* RPAREN
    ;

tableFunctionColumn
    : identifier dataType string? (AS JSON)?
    ;

tableHint
    : WITH LPAREN tableHintItem (COMMA tableHintItem)* RPAREN
    ;

tableHintItem
    : identifier (LPAREN expressionList? RPAREN)?
    ;

joinRelation
    : joinType? joinHint? JOIN relationPrimary joinCriteria?
    | applyType relationPrimary
    ;

joinHint
    : LOOP | HASH | MERGE | REMOTE
    ;

joinType
    : INNER
    | LEFT OUTER?
    | RIGHT OUTER?
    | FULL OUTER?
    | CROSS
    ;

applyType
    : CROSS APPLY
    | OUTER APPLY
    ;

joinCriteria
    : ON expression
    | USING LPAREN identifierList RPAREN
    ;

tableOperator
    : pivotClause
    | unpivotClause
    ;

pivotClause
    : PIVOT LPAREN expression FOR multipartIdentifier IN LPAREN pivotInItem (COMMA pivotInItem)* RPAREN RPAREN tableAlias
    ;

unpivotClause
    : UNPIVOT LPAREN multipartIdentifier FOR multipartIdentifier IN LPAREN identifierList RPAREN RPAREN tableAlias
    ;

pivotInItem
    : identifier
    | string
    | number
    ;

tableAlias
    : (AS? strictIdentifier (LPAREN identifierList RPAREN)?)?
    ;

whereClause
    : WHERE expression
    ;

cursorWhereClause
    : WHERE CURRENT OF GLOBAL? identifier
    ;

groupByClause
    : GROUP BY groupByItem (COMMA groupByItem)* legacyGroupByModifier?
    ;

legacyGroupByModifier
    : WITH (ROLLUP | CUBE)
    ;

groupByItem
    : expression
    | ROLLUP LPAREN expressionList RPAREN
    | CUBE LPAREN expressionList RPAREN
    | GROUPING SETS LPAREN groupingSet (COMMA groupingSet)* RPAREN
    ;

groupingSet
    : LPAREN expressionList? RPAREN
    | expression
    ;

havingClause
    : HAVING expression
    ;

queryOrganization
    : (ORDER BY sortItem (COMMA sortItem)*)?
      (LIMIT expression)?
      (OFFSET expression (ROW | ROWS)?)?
      (FETCH (FIRST | NEXT) expression (ROW | ROWS) ONLY)?
      forOutputClause? queryHintClause?
    ;

forOutputClause
    : FOR (JSON | XML) forOutputMode (COMMA forOutputOption)*
    ;

forOutputMode
    : identifier (LPAREN string RPAREN)?
    ;

forOutputOption
    : identifier identifier?
    | ROOT LPAREN string RPAREN
    ;

sortItem
    : expression (ASC | DESC)?
    ;

// ============ Expressions ============

expression
    : booleanExpression
    ;

booleanExpression
    : NOT booleanExpression                                          #logicalNot
    | valueExpression predicate?                                     #predicatedExpr
    | left=booleanExpression AND right=booleanExpression              #logicalAnd
    | left=booleanExpression OR right=booleanExpression               #logicalOr
    | EXISTS LPAREN query RPAREN                                     #existsExpr
    ;

predicate
    : NOT? BETWEEN lower=valueExpression AND upper=valueExpression
    | NOT? IN LPAREN (expressionList | query) RPAREN
    | NOT? LIKE valueExpression
    | IS NOT? NULL
    | IS NOT? DISTINCT FROM valueExpression
    ;

valueExpression
    : primaryExpression                                              #valueExpressionDefault
    | operator=(MINUS | PLUS) valueExpression                        #unaryExpression
    | valueExpression COLLATE identifier                             #collateExpression
    | left=valueExpression operator=(STAR | SLASH | PERCENT) right=valueExpression   #arithmeticBinary
    | left=valueExpression operator=(PLUS | MINUS) right=valueExpression             #arithmeticBinaryPlusMinus
    | left=valueExpression CONCAT right=valueExpression              #concatExpression
    | left=valueExpression comparisonOperator right=valueExpression  #comparison
    ;

comparisonOperator
    : EQ | NEQ | LT | GT | LTE | GTE
    ;

primaryExpression
    : CASE whenClause+ (ELSE elseExpr=expression)? END              #searchedCase
    | CASE operand=expression whenClause+ (ELSE elseExpr=expression)? END  #simpleCase
    | CAST LPAREN expression AS dataType RPAREN                      #castExpr
    | TRY_CAST LPAREN expression AS dataType RPAREN                  #tryCastExpr
    | CONVERT LPAREN dataType COMMA expression (COMMA expression)? RPAREN #convertExpr
    | TRY_CONVERT LPAREN dataType COMMA expression (COMMA expression)? RPAREN #tryConvertExpr
    | AI_GENERATE_EMBEDDINGS LPAREN expression USE MODEL multipartIdentifier
      (PARAMETERS expression)? RPAREN                                 #generateEmbeddingsExpression
    | JSON_ARRAYAGG LPAREN expression jsonAggregateOrderBy? jsonNullClause?
      (RETURNING JSON)? RPAREN                                       #jsonArrayAggregate
    | JSON_OBJECTAGG LPAREN expression COLON expression jsonNullClause?
      (RETURNING JSON)? RPAREN                                       #jsonObjectAggregate
    | functionName LPAREN STAR RPAREN withinGroupClause? (OVER windowSpec)?             #functionCallStar
    | functionName LPAREN setQuantifier? expressionList RPAREN withinGroupClause? (OVER windowSpec)?  #functionCall
    | functionName LPAREN RPAREN withinGroupClause? (OVER windowSpec)?                  #functionCallEmpty
    | NEXT VALUE FOR multipartIdentifier (OVER LPAREN ORDER BY sortItem (COMMA sortItem)* RPAREN)? #sequenceValueExpression
    | LPAREN query RPAREN                                            #scalarSubquery
    | LPAREN expression COMMA expressionList RPAREN                  #rowExpression
    | LPAREN expression RPAREN                                       #parenthesizedExpression
    | primaryExpression DOT identifier LPAREN expressionList? RPAREN #methodCall
    | primaryExpression DOT identifier                                #dereference
    | identifier                                                     #columnReference
    | number                                                         #numberLiteral
    | string                                                         #stringLiteral
    | MERGE_ACTION                                                   #mergeActionLiteral
    | NULL                                                           #nullLiteral
    | TRUE                                                           #booleanTrue
    | FALSE                                                          #booleanFalse
    | INTERVAL expression identifier                                 #intervalLiteral
    | DEFAULT                                                        #defaultLiteral
    ;

whenClause
    : WHEN condition=expression THEN result=expression
    ;

windowSpec
    : LPAREN (PARTITION BY expressionList)? (ORDER BY sortItem (COMMA sortItem)*)? RPAREN
    ;

jsonAggregateOrderBy
    : ORDER BY sortItem (COMMA sortItem)*
    ;

jsonNullClause
    : (NULL | ABSENT) ON NULL
    ;

withinGroupClause
    : WITHIN GROUP LPAREN ORDER BY sortItem (COMMA sortItem)* RPAREN
    ;

functionName
    : identifier
    | LEFT
    | RIGHT
    | REPLACE
    | CAST
    | VALUES
    | DEFAULT
    ;

expressionList
    : expression (COMMA expression)*
    ;

// ============ DML Statements ============

insertStatement
    : ctes? INSERT topClause? INTO? TABLE? multipartIdentifier
      (LPAREN columnList=identifierList RPAREN)?
      outputClause?
      (query | VALUES valuesClause (COMMA valuesClause)* | DEFAULT VALUES | executeStatement)
    ;

bulkInsertStatement
    : BULK INSERT multipartIdentifier FROM string (WITH LPAREN bulkInsertOptionList? RPAREN)?
    ;

bulkInsertOptionList
    : bulkInsertOption (COMMA bulkInsertOption)*
    ;

bulkInsertOption
    : identifier (EQ (identifier | number | string))?
    ;

valuesClause
    : LPAREN expressionList RPAREN
    ;

updateStatement
    : ctes? UPDATE topClause? multipartIdentifier tableAlias SET assignmentList outputClause? fromClause? (whereClause | cursorWhereClause)? queryHintClause?
    ;

deleteStatement
    : ctes? DELETE topClause? FROM multipartIdentifier tableAlias outputClause? (whereClause | cursorWhereClause)? queryHintClause? #deleteSimple
    | ctes? DELETE topClause? FROM? multipartIdentifier outputClause? FROM relationList (whereClause | cursorWhereClause)? queryHintClause? #deleteFromJoin
    ;

outputClause
    : OUTPUT primaryOutput=outputItemList
      (INTO multipartIdentifier (LPAREN identifierList RPAREN)? (OUTPUT returnedOutput=outputItemList)?)?
    ;

outputItemList
    : outputItem (COMMA outputItem)*
    ;

outputItem
    : (expression | identifier DOT STAR | STAR) (AS? alias=identifier)?
    ;

mergeStatement
    : ctes? MERGE topClause? INTO? multipartIdentifier tableHint? tableAlias
      USING relation
      ON expression
      mergeClause+
      outputClause? queryHintClause?
    ;

mergeClause
    : WHEN MATCHED (AND matchedCondition=expression)? THEN mergeMatchedAction
    | WHEN NOT MATCHED BY SOURCE (AND bySourceCondition=expression)? THEN mergeMatchedBySourceAction
    | WHEN NOT MATCHED (BY TARGET)? (AND notMatchedCondition=expression)? THEN mergeNotMatchedAction
    ;

mergeMatchedAction
    : UPDATE SET assignmentList whereClause?
    | DELETE
    ;

mergeNotMatchedAction
    : INSERT (LPAREN identifierList RPAREN)? (VALUES LPAREN expressionList RPAREN | DEFAULT VALUES) whereClause?
    ;

mergeMatchedBySourceAction
    : UPDATE SET assignmentList whereClause?
    | DELETE whereClause?
    ;

assignmentList
    : assignment (COMMA assignment)*
    ;

assignment
    : multipartIdentifier (EQ | COMPOUND_ASSIGNMENT) expression
    ;

// ============ DDL Statements ============

externalModelStatement
    : CREATE EXTERNAL MODEL identifier (AUTHORIZATION identifier)? indexOptionClause
    | ALTER EXTERNAL MODEL identifier SET LPAREN indexOptionList RPAREN
    | DROP EXTERNAL MODEL identifier
    ;

createIndexStatement
    : CREATE UNIQUE? (CLUSTERED | NONCLUSTERED)? COLUMNSTORE? INDEX multipartIdentifier
      ON multipartIdentifier (LPAREN indexElementList RPAREN)?
      (INCLUDE LPAREN identifierList RPAREN)?
      whereClause?
      indexOptionClause?
    | CREATE VECTOR INDEX multipartIdentifier ON multipartIdentifier LPAREN indexElementList RPAREN
      (WITH LPAREN COMMA? indexOptionList RPAREN)? (ON (identifier | string))?
    ;

createStatisticsStatement
    : CREATE STATISTICS multipartIdentifier
      ON multipartIdentifier LPAREN identifierList RPAREN
      whereClause?
    ;

updateStatisticsStatement
    : UPDATE STATISTICS tableName=multipartIdentifier statsName=multipartIdentifier?
      (WITH updateStatisticsOptionList)?
    ;

dropStatisticsStatement
    : DROP STATISTICS multipartIdentifier (COMMA multipartIdentifier)*
    ;

updateStatisticsOptionList
    : updateStatisticsOption (COMMA updateStatisticsOption)*
    ;

updateStatisticsOption
    : identifier (EQ (identifier | number | string))?
    ;

indexOptionClause
    : WITH LPAREN indexOptionList RPAREN
    ;

indexOptionList
    : indexOption (COMMA indexOption)*
    ;

indexOption
    : identifier (EQ indexOptionValue)?
    ;

indexOptionValue
    : identifier
    | ON
    | OFF
    | number
    | string
    ;

dropIndexStatement
    : DROP INDEX (IF EXISTS)? multipartIdentifier ON multipartIdentifier indexOptionClause?
    ;

alterIndexStatement
    : ALTER INDEX (indexName=multipartIdentifier | ALL)
      ON tableName=multipartIdentifier
      alterIndexAction
      alterIndexOption*
    ;

alterIndexAction
    : REBUILD
    | REORGANIZE
    | DISABLE
    ;

alterIndexOption
    : identifier
    | LPAREN .+? RPAREN
    | EQ
    | number
    | string
    | COMMA
    ;

indexElementList
    : indexElement (COMMA indexElement)*
    ;

indexElement
    : expression (ASC | DESC)?
    ;

createTableStatement
    : CREATE EXTERNAL? TEMPORARY? TABLE (IF NOT EXISTS)? multipartIdentifier
      (LPAREN tableElementList RPAREN)?
      commentClause?
      (temporalTableOptions | externalTableOptionClause)?
      (AS query)?
    | CREATE TEMPORARY? TABLE (IF NOT EXISTS)? target=multipartIdentifier LIKE source=multipartIdentifier
    ;

temporalTableOptions
    : WITH LPAREN temporalSystemVersioning RPAREN
    ;

temporalSystemVersioning
    : SYSTEM_VERSIONING EQ (OFF | ON (LPAREN temporalVersioningOption (COMMA temporalVersioningOption)* RPAREN)?)
    ;

temporalVersioningOption
    : HISTORY_TABLE EQ multipartIdentifier
    | DATA_CONSISTENCY_CHECK EQ (ON | OFF)
    | HISTORY_RETENTION_PERIOD EQ (INFINITE | number identifier)
    ;

externalObjectStatement
    : CREATE EXTERNAL DATA SOURCE multipartIdentifier .+?
    | DROP EXTERNAL DATA SOURCE (IF EXISTS)? multipartIdentifier
    | CREATE EXTERNAL FILE FORMAT multipartIdentifier .+?
    | DROP EXTERNAL FILE FORMAT (IF EXISTS)? multipartIdentifier
    | CREATE DATABASE SCOPED CREDENTIAL multipartIdentifier .+?
    | ALTER DATABASE SCOPED CREDENTIAL multipartIdentifier .+?
    | DROP DATABASE SCOPED CREDENTIAL (IF EXISTS)? multipartIdentifier
    | CREATE CREDENTIAL multipartIdentifier .+?
    | ALTER CREDENTIAL multipartIdentifier .+?
    | DROP CREDENTIAL multipartIdentifier
    ;

externalTableOptionClause
    : WITH LPAREN externalTableOptionContent* RPAREN
    ;

externalTableOptionContent
    : LPAREN externalTableOptionContent* RPAREN
    | identifier
    | number
    | string
    | COMMA
    | EQ
    ;

declareTableVariableStatement
    : DECLARE identifier AS? TABLE LPAREN tableElementList RPAREN
    ;

declareScalarVariableStatement
    : DECLARE scalarVariableDeclaration (COMMA scalarVariableDeclaration)*
    ;

scalarVariableDeclaration
    : identifier AS? dataType (EQ expression)?
    ;

createSchemaStatement
    : CREATE SCHEMA identifier
    ;

databaseStatement
    : CREATE DATABASE identifier .*?
    | ALTER DATABASE identifier .+?
    | DROP DATABASE (IF EXISTS)? identifier
    ;

principalStatement
    : CREATE (LOGIN | USER | ROLE) .+?
    | ALTER (LOGIN | USER | ROLE) .+?
    | DROP (LOGIN | USER | ROLE) (IF EXISTS)? .+?
    ;

alterSchemaStatement
    : ALTER SCHEMA targetSchema=identifier TRANSFER objectScope? source=multipartIdentifier
    ;

typeStatement
    : CREATE TYPE multipartIdentifier FROM dataType (NULL | NOT NULL)?
    | CREATE TYPE multipartIdentifier AS TABLE LPAREN tableElementList RPAREN
    | DROP TYPE (IF EXISTS)? multipartIdentifier
    ;

sequenceStatement
    : (CREATE | ALTER) SEQUENCE multipartIdentifier .+?
    | DROP SEQUENCE (IF EXISTS)? multipartIdentifier
    ;

securityObjectStatement
    : CREATE MASTER KEY .+?
    | ALTER MASTER KEY .+?
    | DROP MASTER KEY
    | CREATE CERTIFICATE multipartIdentifier .+?
    | ALTER CERTIFICATE multipartIdentifier .+?
    | DROP CERTIFICATE multipartIdentifier
    | CREATE (ASYMMETRIC | SYMMETRIC) KEY multipartIdentifier .+?
    | ALTER (ASYMMETRIC | SYMMETRIC) KEY multipartIdentifier .+?
    | DROP (ASYMMETRIC | SYMMETRIC) KEY multipartIdentifier
    ;

securityPolicyStatement
    : CREATE SECURITY POLICY multipartIdentifier securityPolicyCreateBody?
    | ALTER SECURITY POLICY multipartIdentifier securityPolicyAlterBody
    | DROP SECURITY POLICY (IF EXISTS)? multipartIdentifier
    ;

securityPolicyCreateBody
    : ADD securityPredicate (COMMA ADD? securityPredicate)* securityPolicyState?
    | securityPolicyState
    ;

securityPolicyAlterBody
    : ADD securityPredicate (COMMA ADD? securityPredicate)* securityPolicyState?
    | DROP (FILTER | BLOCK) PREDICATE ON multipartIdentifier securityPredicateTiming?
    | securityPolicyState
    ;

securityPredicate
    : (FILTER | BLOCK) PREDICATE .+? ON target=multipartIdentifier securityPredicateTiming?
    ;

securityPredicateTiming
    : AFTER (INSERT | UPDATE)
    | BEFORE (UPDATE | DELETE)
    ;

securityPolicyState
    : WITH LPAREN STATE EQ (ON | OFF) RPAREN
    ;

createSynonymStatement
    : CREATE SYNONYM multipartIdentifier FOR multipartIdentifier
    ;

createProcedureStatement
    : CREATE (OR ALTER)? (PROC | PROCEDURE) multipartIdentifier .+?
    ;

createFunctionStatement
    : CREATE (OR ALTER)? FUNCTION multipartIdentifier .+?
    ;

alterFunctionStatement
    : ALTER FUNCTION multipartIdentifier .+?
    ;

alterProcedureStatement
    : ALTER (PROC | PROCEDURE) multipartIdentifier .+?
    ;

createTriggerStatement
    : CREATE (OR ALTER)? TRIGGER multipartIdentifier ON multipartIdentifier .+?
    ;

createViewStatement
    : CREATE (OR (REPLACE | ALTER))? VIEW (IF NOT EXISTS)? multipartIdentifier
      (LPAREN viewColumnList=identifierList RPAREN)?
      viewOptionClause?
      AS query (WITH CHECK OPTION)?
    ;

alterViewStatement
    : ALTER VIEW multipartIdentifier
      (LPAREN viewColumnList=identifierList RPAREN)?
      viewOptionClause?
      AS query (WITH CHECK OPTION)?
    ;

viewOptionClause
    : WITH identifier (COMMA identifier)*
    ;

dropTableStatement
    : DROP TABLE (IF EXISTS)? multipartIdentifier (COMMA multipartIdentifier)*
    ;

dropViewStatement
    : DROP VIEW (IF EXISTS)? multipartIdentifier (COMMA multipartIdentifier)*
    ;

dropSchemaStatement
    : DROP SCHEMA (IF EXISTS)? identifier
    ;

dropSynonymStatement
    : DROP SYNONYM (IF EXISTS)? multipartIdentifier
    ;

dropProcedureStatement
    : DROP (PROC | PROCEDURE) (IF EXISTS)? multipartIdentifier
    ;

dropFunctionStatement
    : DROP FUNCTION (IF EXISTS)? multipartIdentifier
    ;

dropTriggerStatement
    : DROP TRIGGER (IF EXISTS)? multipartIdentifier
    ;

truncateTableStatement
    : TRUNCATE TABLE? multipartIdentifier truncateTableOption?
    ;

truncateTableOption
    : WITH LPAREN PARTITIONS LPAREN truncatePartition (COMMA truncatePartition)* RPAREN RPAREN
    ;

truncatePartition
    : expression (TO expression)?
    ;

alterTableStatement
    : ALTER TABLE multipartIdentifier RENAME (TO | AS)? multipartIdentifier   #alterTableRename
    | ALTER TABLE multipartIdentifier ADD (tableColumnDefinition COMMA)* temporalPeriodDefinition #alterTableAddTemporalPeriod
    | ALTER TABLE multipartIdentifier DROP PERIOD FOR SYSTEM_TIME            #alterTableDropTemporalPeriod
    | ALTER TABLE multipartIdentifier SET LPAREN temporalSystemVersioning RPAREN #alterTableSystemVersioning
    | ALTER TABLE multipartIdentifier ADD COLUMN? identifier dataType         #alterTableAddColumn
    | ALTER TABLE multipartIdentifier ADD CONSTRAINT identifier PRIMARY KEY LPAREN identifierList RPAREN #alterTableAddPrimaryKeyConstraint
    | ALTER TABLE multipartIdentifier ADD CONSTRAINT identifier FOREIGN KEY LPAREN localColumns=identifierList RPAREN REFERENCES refTable=multipartIdentifier (LPAREN refColumns=identifierList RPAREN)? #alterTableAddForeignKeyConstraint
    | ALTER TABLE multipartIdentifier ADD CONSTRAINT identifier CHECK LPAREN expression RPAREN #alterTableAddCheckConstraint
    | ALTER TABLE multipartIdentifier DROP CONSTRAINT identifier              #alterTableDropConstraint
    | ALTER TABLE multipartIdentifier alterTableAction                        #alterTableOther
    ;

alterTableAction
    : DROP COLUMN identifier
    | SET LPAREN propertyList RPAREN
    | COMMENT EQ? string
    | .+?
    ;

useStatement
    : USE identifier
    ;

setStatement
    : SET optionName=identifier tableName=multipartIdentifier (ON | OFF) #setIdentityInsertStatement
    | SET TRANSACTION identifier identifier identifier identifier?         #setTransactionIsolationStatement
    | SET identifier EQ expression                                        #setOptionStatement
    | SET identifier (ON | OFF)?                                          #setOptionStatement
    | SET identifier setSessionOptionValue+                               #setSessionOptionStatement
    ;

setSessionOptionValue
    : identifier
    | ON
    | OFF
    | number
    | string
    | PLUS
    | MINUS
    | COMMA
    ;

executeStatement
    : (EXEC | EXECUTE) .+?
    ;

transactionStatement
    : BEGIN (TRAN | TRANSACTION) identifier?
    | COMMIT (TRAN | TRANSACTION)? identifier?
    | ROLLBACK (TRAN | TRANSACTION)? identifier?
    | SAVE (TRAN | TRANSACTION) identifier
    ;

backupRestoreStatement
    : BACKUP (DATABASE | LOG) multipartIdentifier .+?
    | RESTORE DATABASE multipartIdentifier .+?
    ;

dbccStatement
    : DBCC CHECKTABLE LPAREN multipartIdentifier RPAREN .*?
    | DBCC identifier LPAREN multipartIdentifier COMMA (identifier | string) RPAREN .*?
    | DBCC CHECKDB LPAREN? (identifier | string)? RPAREN? .*?
    | DBCC .+?
    ;

scriptControlStatement
    : IF .+?
    | BEGIN TRY .+? END TRY BEGIN CATCH .+? END CATCH
    | PRINT .+?
    | THROW .+?
    | RAISERROR .+?
    | WAITFOR (DELAY | TIME) string
    | KILL (number | string | identifier) (WITH STATUSONLY)?
    | DECLARE identifier INSENSITIVE? SCROLL? CURSOR cursorOption* FOR cursorQuery=query
      (FOR (READ_ONLY | UPDATE (OF identifierList)?))?
    | OPEN identifier
    | FETCH (fetchDirection? FROM)? GLOBAL? identifier (INTO identifierList)?
    | CLOSE identifier
    | DEALLOCATE identifier
    | RETURN .*?
    ;

cursorOption
    : LOCAL
    | GLOBAL
    | FORWARD_ONLY
    | SCROLL
    | STATIC
    | KEYSET
    | DYNAMIC
    | FAST_FORWARD
    | READ_ONLY
    | SCROLL_LOCKS
    | OPTIMISTIC
    | TYPE_WARNING
    ;

fetchDirection
    : NEXT
    | PRIOR
    | FIRST
    | LAST
    | (ABSOLUTE | RELATIVE) ((PLUS | MINUS)? number | VARIABLE_IDENTIFIER)
    ;

grantStatement
    : GRANT permissionList ON permissionTarget TO .+?
    ;

revokeStatement
    : REVOKE permissionList ON permissionTarget (FROM | TO) .+?
    ;

denyStatement
    : DENY permissionList ON permissionTarget TO .+?
    ;

permissionList
    : permissionItem (COMMA permissionItem)*
    ;

permissionItem
    : ~(ON | COMMA | LPAREN | RPAREN | SEMI)+ permissionColumns?
    ;

permissionTarget
    : objectScope? multipartIdentifier permissionColumns?
    | SCHEMA DOUBLE_COLON multipartIdentifier
    ;

permissionColumns
    : LPAREN identifierList RPAREN
    ;

objectScope
    : OBJECT DOUBLE_COLON
    ;

showStatement
    : SHOW .+? TABLE multipartIdentifier
    | SHOW .+?
    ;

describeStatement
    : (DESCRIBE | DESC) .+?
    ;

commentStatement
    : COMMENT ON (TABLE multipartIdentifier | COLUMN multipartIdentifier)
      IS string
    ;

// ============ DDL Helpers ============

tableElementList
    : tableElement (COMMA tableElement)*
    ;

tableElement
    : tableColumnDefinition
    | temporalPeriodDefinition
    ;

tableColumnDefinition
    : identifier dataType columnConstraint*
    | identifier AS expression PERSISTED?
    ;

temporalPeriodDefinition
    : PERIOD FOR SYSTEM_TIME LPAREN identifier COMMA identifier RPAREN
    ;

columnConstraint
    : NOT NULL
    | NULL
    | COMMENT string
    | (CONSTRAINT identifier)? DEFAULT expression
    | GENERATED ALWAYS AS ROW (START | END) HIDDEN_COLUMN?
    | IDENTITY LPAREN NUMBER_LITERAL COMMA NUMBER_LITERAL RPAREN
    | PRIMARY KEY
    | UNIQUE
    ;

commentClause
    : COMMENT string
    ;

propertyList
    : property (COMMA property)*
    ;

property
    : string EQ string
    ;

dataType
    : identifier (LPAREN dataTypeParameter (COMMA dataTypeParameter)* RPAREN)?
    | identifier LT dataType (COMMA dataType)* GT
    ;

dataTypeParameter
    : NUMBER_LITERAL
    | identifier
    ;

// ============ Common ============

multipartIdentifier
    : identifier (DOT identifier)*
    ;

qualifiedName
    : identifier (DOT identifier)*
    ;

identifierList
    : identifier (COMMA identifier)*
    ;

identifier
    : IDENTIFIER
    | VARIABLE_IDENTIFIER
    | BACKQUOTED_IDENTIFIER
    | DOUBLE_QUOTED_IDENTIFIER
    | nonReservedKeyword
    ;

strictIdentifier
    : IDENTIFIER
    | VARIABLE_IDENTIFIER
    | BACKQUOTED_IDENTIFIER
    | DOUBLE_QUOTED_IDENTIFIER
    | nonReservedKeyword
    ;

nonReservedKeyword
    : ADD | APPLY | ASC | ASYMMETRIC | BEFORE | BLOCK | CAST | CERTIFICATE | COLLATE | COLUMN | COMMENT | CONTAINED | CREDENTIAL | SYSTEM | REPEATABLE | TABLESAMPLE | CURRENT | DATA | DEFAULT
    | BACKUP | BEGIN | BULK | CHECK | CHECKDB | CHECKTABLE | CLUSTERED | COLUMNSTORE | COMMIT | CONSTRAINT | DATABASE | DBCC | DECLARE | DESCRIBE | DESC | DISABLE | DISK | END | EXEC | EXECUTE | EXISTS | EXTERNAL | FALSE | FILE | FILTER | FORMAT
    | DEALLOCATE | DYNAMIC | ENCRYPTION | FOREIGN | GLOBAL | IDENTITY | INCLUDE | INDEX | INTERVAL | JSON | JSON_ARRAYAGG | JSON_OBJECTAGG | RETURNING | ABSENT | KEY | KEYSET | LIKE | LIMIT | LOCAL | LOG | LOGIN | LOOP | HASH | REMOTE | MASTER | MAXDOP | MEMBER | NOLOCK | NONCLUSTERED | NULL | OFF | OPEN | OPTION | OPTIMIZE
    | ABSOLUTE | CLOSE | CURSOR | DENY | FAST_FORWARD | FETCH | FIRST | LAST | INSENSITIVE | OPTIMISTIC | SCROLL_LOCKS | TYPE_WARNING | FOR | FORWARD_ONLY | GRANT | GROUPING | NEXT | OBJECT | OF | OFFSET | ONLY | OUTPUT | OVER | PARTITION | PARTITIONS | PASSWORD | PERCENT_KEYWORD | POLICY | PREDICATE | PRIOR | READ_ONLY | RELATIVE | REPLACE | RENAME | REVOKE | ROOT | ROLLUP | ROW | ROWS
    | AFTER | CATCH | CONTAINSTABLE | CUBE | DELAY | FREETEXTTABLE | FUNCTION | KILL | PERSISTED | PRIMARY | PRINT | PROC | PROCEDURE | RAISERROR | REBUILD | RECOMPILE | REFERENCES | REORGANIZE | RESTORE | RETURN | ROLE | ROLLBACK | SAVE | SCHEMA | SCOPED | SECRET | SECURITY | SEQUENCE | SET | SETS | SHOW | SOURCE | STATE | STATISTICS | STATUSONLY | SYNONYM | SYSTEM_TIME | TABLE | TARGET | TEMPORARY | THROW | TIES | TIME | TO | TOP | TRAN | TRANSACTION | TRANSFER | TRIGGER | TRUE | TRY | TRY_CAST | TRY_CONVERT | TRUNCATE | TYPE | USE | USER | VALUE | VALUES | VIEW | WAITFOR
    | AI_GENERATE_EMBEDDINGS | AI_GENERATE_CHUNKS | MODEL | PARAMETERS | AUTHORIZATION
    | CHUNK_TYPE | CHUNK_SIZE | OVERLAP | ENABLE_CHUNK_SET_ID | FIXED
    | VECTOR | VECTOR_SEARCH | SIMILAR_TO | METRIC | TOP_N | APPROXIMATE
    | CONVERT | SCROLL | STATIC | SYMMETRIC
    | UNIQUE | WITHIN | XML | XMLNAMESPACES
    | ALWAYS | DATA_CONSISTENCY_CHECK | GENERATED | HIDDEN_COLUMN | HISTORY_RETENTION_PERIOD | HISTORY_TABLE | INFINITE | PERIOD | START | SYSTEM_VERSIONING
    ;

number
    : NUMBER_LITERAL
    ;

string
    : STRING_LITERAL
    | DOUBLE_QUOTED_STRING
    ;
