// AUTO-GENERATED FILE. DO NOT MODIFY.

// This file is an auto-generated file by Ballerina persistence layer for model.
// It should not be modified by hand.

import ballerina/jballerina.java;
import ballerina/persist;
import ballerinax/persist.inmemory;

const FOOD_ORDER = "foodorders";
final isolated table<FoodOrder> key(id) foodordersTable = table [];

# In-Memory persist client.
public isolated client class Client {
    *persist:AbstractPersistClient;

    private final map<inmemory:InMemoryClient> persistClients;

    public isolated function init() returns persist:Error? {
        final map<inmemory:TableMetadata> metadata = {
            [FOOD_ORDER]: {
                keyFields: ["id"],
                query: queryFoodorders,
                queryOne: queryOneFoodorders
            }
        };
        self.persistClients = {[FOOD_ORDER]: check new (metadata.get(FOOD_ORDER).cloneReadOnly())};
    }

    # Get rows from FoodOrder table.

    #

    # + targetType - Defines which fields to retrieve from the results

    # + return - A collection of matching records or an error
    isolated resource function get foodorders(FoodOrderTargetType targetType = <>) returns stream<targetType, persist:Error?> = @java:Method {
        'class: "io.ballerina.stdlib.persist.inmemory.datastore.InMemoryProcessor",
        name: "query"
    } external;

    # Get row from FoodOrder table.

    #

    # + id - The value of the primary key field id

    # + targetType - Defines which fields to retrieve from the result

    # + return - The matching record or an error
    isolated resource function get foodorders/[int id](FoodOrderTargetType targetType = <>) returns targetType|persist:Error = @java:Method {
        'class: "io.ballerina.stdlib.persist.inmemory.datastore.InMemoryProcessor",
        name: "queryOne"
    } external;

    # Insert rows into FoodOrder table.

    #

    # + data - A list of records to be inserted

    # + return - The primary key value(s) of the inserted rows or an error
    isolated resource function post foodorders(FoodOrderInsert[] data) returns int[]|persist:Error {
        int[] keys = [];
        foreach FoodOrderInsert value in data {
            lock {
                if foodordersTable.hasKey(value.id) {
                    return persist:getAlreadyExistsError("FoodOrder", value.id);
                }
                foodordersTable.put(value.clone());
            }
            keys.push(value.id);
        }
        return keys;
    }

    # Update row in FoodOrder table.

    #

    # + id - The value of the primary key field id

    # + value - The record containing updated field values

    # + return - The updated record or an error
    isolated resource function put foodorders/[int id](FoodOrderUpdate value) returns FoodOrder|persist:Error {
        lock {
            if !foodordersTable.hasKey(id) {
                return persist:getNotFoundError("FoodOrder", id);
            }
            FoodOrder foodorder = foodordersTable.get(id);
            foreach var [k, v] in value.clone().entries() {
                foodorder[k] = v;
            }
            foodordersTable.put(foodorder);
            return foodorder.clone();
        }
    }

    # Delete row from FoodOrder table.

    #

    # + id - The value of the primary key field id

    # + return - The deleted record or an error
    isolated resource function delete foodorders/[int id]() returns FoodOrder|persist:Error {
        lock {
            if !foodordersTable.hasKey(id) {
                return persist:getNotFoundError("FoodOrder", id);
            }
            return foodordersTable.remove(id).clone();
        }
    }

    # Close the database client and release connections.

    #

    # + return - An error if closing fails
    public isolated function close() returns persist:Error? {
        return ();
    }
}

isolated function queryFoodorders(string[] fields) returns stream<record {}, persist:Error?> {
    table<FoodOrder> key(id) foodordersClonedTable;
    lock {
        foodordersClonedTable = foodordersTable.clone();
    }
    return from record {} 'object in foodordersClonedTable
        select persist:filterRecord({
                                        ...'object
                                    }, fields);
}

isolated function queryOneFoodorders(anydata key) returns record {}|persist:NotFoundError {
    table<FoodOrder> key(id) foodordersClonedTable;
    lock {
        foodordersClonedTable = foodordersTable.clone();
    }
    from record {} 'object in foodordersClonedTable
    where persist:getKey('object, ["id"]) == key
    do {
        return {
            ...'object
        };
    };
    return persist:getNotFoundError("FoodOrder", key);
}

